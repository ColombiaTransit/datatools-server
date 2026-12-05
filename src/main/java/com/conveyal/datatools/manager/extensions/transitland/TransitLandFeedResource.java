package com.conveyal.datatools.manager.extensions.transitland;

import com.conveyal.datatools.common.utils.CloseableHttpURLConnection;
import com.conveyal.datatools.manager.DataManager;
import com.conveyal.datatools.manager.extensions.ExternalFeedResource;
import com.conveyal.datatools.manager.extensions.mobilitydatabase.MobilityDatabaseFeedResource;
import com.conveyal.datatools.manager.models.ExternalFeedSourceProperty;
import com.conveyal.datatools.manager.models.FeedRetrievalMethod;
import com.conveyal.datatools.manager.models.FeedSource;
import com.conveyal.datatools.manager.models.FeedVersion;
import com.conveyal.datatools.manager.models.Project;
import com.conveyal.datatools.manager.persistence.Persistence;
import com.conveyal.datatools.manager.utils.json.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.conveyal.datatools.manager.models.ExternalFeedSourceProperty.constructId;

public class TransitLandFeedResource implements ExternalFeedResource {
    private static final Logger LOG = LoggerFactory.getLogger(TransitLandFeedResource.class);
    private static final String DEFAULT_API = "https://transit.land/api/v2/rest/feeds";
    private static final String LEGACY_API = "https://transit.land/api/v1/feeds";
    private static final String ONESTOP_ID = "onestop_id";
    private static final String IMPORTED_URL = "imported_url";

    private final String api;
    private final String apiKey;

    public TransitLandFeedResource() {
        this(DataManager.getConfigPropertyAsText("extensions.transitland.api", DEFAULT_API),
                System.getenv("TRANSITLAND_API_KEY"));
    }

    TransitLandFeedResource(String api, String apiKey) {
        this.api = LEGACY_API.equals(api) ? DEFAULT_API : api;
        this.apiKey = apiKey;
    }

    @Override
    public String getResourceType() {
        return "TRANSITLAND";
    }

    @Override
    public void importFeedsForProject(Project project, String authHeader) throws IOException {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IOException("Set TRANSITLAND_API_KEY on the Data Tools server before synchronizing Transitland.");
        }
        URI endpoint = URI.create(api);
        String query = "spec=gtfs&limit=100";
        if (project.bounds != null) {
            query += "&bbox=" + project.bounds.toTransitLandString();
        }

        // Finish reading the catalog before making any database changes.
        URI page = URI.create(endpoint + (endpoint.getRawQuery() == null ? "?" : "&") + query);
        Set<URI> visited = new HashSet<>();
        Map<String, TransitLandFeed> catalog = new LinkedHashMap<>();
        while (page != null) {
            if (!visited.add(page)) {
                throw new IOException("Transitland returned a repeated pagination link.");
            }
            TransitLandFeeds result = readPage(page);
            for (TransitLandFeed feed : result.feeds) {
                if (feed != null && feed.onestopId != null && !feed.onestopId.isBlank()) {
                    catalog.putIfAbsent(feed.onestopId, feed);
                }
            }

            String next = result.meta == null ? null : result.meta.next;
            page = next == null || next.isBlank() ? null : page.resolve(next);
            if (page != null && (!Objects.equals(endpoint.getScheme(), page.getScheme())
                    || !Objects.equals(endpoint.getAuthority(), page.getAuthority())
                    || !Objects.equals(endpoint.getPath(), page.getPath()))) {
                throw new IOException("Transitland returned a pagination link outside the configured feeds endpoint.");
            }
        }
        synchronized (Persistence.feedSources) {
            applyCatalog(project, catalog);
        }
    }

    private TransitLandFeeds readPage(URI page) throws IOException {
        try (CloseableHttpURLConnection handle = new CloseableHttpURLConnection(page.toURL())) {
            HttpURLConnection connection = handle.getConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(30_000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("apikey", apiKey.strip());
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("Transitland feeds API returned HTTP " + status + ".");
            }
            try (InputStream input = connection.getInputStream()) {
                TransitLandFeeds result = JsonUtil.objectMapper.readValue(input, TransitLandFeeds.class);
                if (result == null || result.feeds == null) {
                    throw new IOException("Transitland response did not contain a feeds array.");
                }
                return result;
            }
        }
    }

    // Serialize local writes so concurrent synchronizations see each other's new feeds.
    private void applyCatalog(Project project, Map<String, TransitLandFeed> catalog) {
        Map<String, FeedSource> linked = new HashMap<>();
        Map<String, FeedSource> byLocalId = new HashMap<>();
        Set<String> usedUrls = new HashSet<>();
        Set<String> mobilityDatabaseOnestopIds = new HashSet<>();
        for (FeedSource source : project.retrieveProjectFeedSources()) {
            byLocalId.put(source.id, source);
            ExternalFeedSourceProperty property = getProperty(source, ONESTOP_ID);
            if (property != null) {
                linked.putIfAbsent(property.value, source);
            }
            ExternalFeedSourceProperty mobilityOnestopId = Persistence.externalFeedSourceProperties.getById(
                    constructId(source, MobilityDatabaseFeedResource.RESOURCE_TYPE, MobilityDatabaseFeedResource.TRANSITLAND_ONESTOP_ID));
            if (mobilityOnestopId != null) mobilityDatabaseOnestopIds.add(mobilityOnestopId.value);
            if (source.url != null) {
                usedUrls.add(source.url.toExternalForm());
            }
        }

        for (TransitLandFeed feed : catalog.values()) {
            URL url = publicStaticUrl(feed);
            if (url == null) continue;
            String urlText = url.toExternalForm();
            // The same local ID on retry recovers an import interrupted before saving its Onestop property.
            String localId = UUID.nameUUIDFromBytes(
                    ("TRANSITLAND:" + project.id + ":" + feed.onestopId).getBytes(StandardCharsets.UTF_8)).toString();
            FeedSource source = linked.get(feed.onestopId);
            if (source == null) source = byLocalId.get(localId);
            if (source == null) {
                // A manually managed feed may already use this URL. Do not adopt or duplicate it.
                if (usedUrls.contains(urlText) || mobilityDatabaseOnestopIds.contains(feed.onestopId)) continue;
                String name = feed.name == null || feed.name.isBlank() ? feed.onestopId : feed.name;
                source = new FeedSource(name, project.id, FeedRetrievalMethod.FETCHED_AUTOMATICALLY);
                source.id = localId;
                source.url = url;
                Persistence.feedSources.create(source);
            }
            if (getProperty(source, ONESTOP_ID) == null) {
                saveProperty(source, ONESTOP_ID, feed.onestopId);
            }

            ExternalFeedSourceProperty importedUrl = getProperty(source, IMPORTED_URL);
            String currentUrl = source.url == null ? null : source.url.toExternalForm();
            // Only refresh a source URL when it still matches the last catalog-managed value.
            if (importedUrl != null && Objects.equals(currentUrl, importedUrl.value) && !urlText.equals(currentUrl)
                    && !usedUrls.contains(urlText)) {
                Persistence.feedSources.updateField(source.id, "url", url);
                currentUrl = urlText;
            }
            if (urlText.equals(currentUrl)) {
                saveProperty(source, IMPORTED_URL, urlText);
                usedUrls.add(urlText);
            }
        }
        LOG.info("Processed {} Transitland entries for project {}", catalog.size(), project.id);
    }

    private static URL publicStaticUrl(TransitLandFeed feed) {
        if (!"GTFS".equalsIgnoreCase(feed.spec) || feed.urls == null || feed.urls.staticCurrent == null
                || (feed.authorization != null && feed.authorization.type != null && !feed.authorization.type.isBlank())) {
            return null;
        }
        try {
            URL url = new URL(feed.urls.staticCurrent);
            if (("https".equals(url.getProtocol()) || "http".equals(url.getProtocol()))
                    && !url.getHost().isBlank() && url.getUserInfo() == null) {
                return url;
            }
        } catch (MalformedURLException ignored) {
            // A catalog entry can lack a usable producer URL.
        }
        return null;
    }

    private ExternalFeedSourceProperty getProperty(FeedSource source, String name) {
        return Persistence.externalFeedSourceProperties.getById(constructId(source, getResourceType(), name));
    }

    private void saveProperty(FeedSource source, String name, String value) {
        ExternalFeedSourceProperty existing = getProperty(source, name);
        if (existing == null) {
            Persistence.externalFeedSourceProperties.create(
                    new ExternalFeedSourceProperty(source, getResourceType(), name, value));
        } else if (!value.equals(existing.value)) {
            Persistence.externalFeedSourceProperties.updateField(existing.id, "value", value);
        }
    }

    @Override
    public void feedSourceCreated(FeedSource source, String authHeader) {
    }

    @Override
    public void propertyUpdated(ExternalFeedSourceProperty property, String previousValue, String authHeader) {
    }

    @Override
    public void feedVersionCreated(FeedVersion feedVersion, String authHeader) {
    }
}
