package com.conveyal.datatools.manager.extensions.mobilitydatabase;

import com.conveyal.datatools.common.utils.CloseableHttpURLConnection;
import com.conveyal.datatools.manager.extensions.CatalogConfigurationException;
import com.conveyal.datatools.manager.extensions.ExternalFeedResource;
import com.conveyal.datatools.manager.models.Bounds;
import com.conveyal.datatools.manager.models.ExternalFeedSourceProperty;
import com.conveyal.datatools.manager.models.FeedRetrievalMethod;
import com.conveyal.datatools.manager.models.FeedSource;
import com.conveyal.datatools.manager.models.FeedVersion;
import com.conveyal.datatools.manager.models.Project;
import com.conveyal.datatools.manager.persistence.Persistence;
import com.conveyal.datatools.manager.utils.json.JsonUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.conveyal.datatools.manager.models.ExternalFeedSourceProperty.constructId;

public class MobilityDatabaseFeedResource implements ExternalFeedResource {
    private static final Logger LOG = LoggerFactory.getLogger(MobilityDatabaseFeedResource.class);
    public static final String RESOURCE_TYPE = "MOBILITYDATABASE";
    public static final String TRANSITLAND_ONESTOP_ID = "transitland_onestop_id";
    private static final String FEED_ID = "id";
    private static final String IMPORTED_URL = "imported_url";
    private static final int PAGE_SIZE = 100;

    private final String api;
    private final String refreshToken;

    public MobilityDatabaseFeedResource() {
        this("https://api.mobilitydatabase.org/v1", System.getenv("MOBILITY_DATABASE_REFRESH_TOKEN"));
    }

    MobilityDatabaseFeedResource(String api, String refreshToken) {
        this.api = api;
        this.refreshToken = refreshToken;
    }

    @Override
    public String getResourceType() {
        return RESOURCE_TYPE;
    }

    @Override
    public void importFeedsForProject(Project project, String authHeader) throws IOException {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new CatalogConfigurationException(
                    "Mobility Database sync is unavailable because its refresh token is missing. "
                            + "Ask your Datatools administrator to set MOBILITY_DATABASE_REFRESH_TOKEN on the server "
                            + "and redeploy it.");
        }

        String query = "?status=active&limit=" + PAGE_SIZE;
        Bounds bounds = project.bounds;
        if (bounds != null) {
            if (!bounds.areValid()) throw new IOException("Invalid project bounding box.");
            query += String.format(Locale.ROOT,
                    "&dataset_latitudes=%.6f,%.6f&dataset_longitudes=%.6f,%.6f",
                    bounds.south, bounds.north, bounds.west, bounds.east);
        }

        String accessToken = getAccessToken();
        Map<String, JsonNode> catalog;
        if (bounds == null) {
            catalog = readCatalog(query, accessToken);
        } else {
            // The upstream partial filter excludes feeds contained by the project.
            catalog = readCatalog(query + "&bounding_filter_method=partially_enclosed", accessToken);
            readCatalog(query + "&bounding_filter_method=completely_enclosed", accessToken)
                    .forEach(catalog::putIfAbsent);
            int candidates = catalog.size();
            catalog.values().removeIf(feed -> !overlapsProject(feed, bounds));
            LOG.info("Kept {} of {} Mobility Database entries within project {} bounds",
                    catalog.size(), candidates, project.id);
        }

        // Read every page before making any catalog changes.
        synchronized (Persistence.feedSources) {
            applyCatalog(project, catalog);
        }
    }

    private Map<String, JsonNode> readCatalog(String query, String accessToken) throws IOException {
        Map<String, JsonNode> catalog = new LinkedHashMap<>();
        for (int offset = 0; ; offset += PAGE_SIZE) {
            JsonNode page = request("/gtfs_feeds" + query + "&offset=" + offset, accessToken, null);
            if (page == null || !page.isArray()) {
                throw new IOException("Mobility Database did not return a GTFS feed array.");
            }
            int previousSize = catalog.size();
            for (JsonNode feed : page) {
                String id = feed.path("id").asText("");
                if (!id.isBlank()) catalog.putIfAbsent(id, feed);
            }
            if (page.size() < PAGE_SIZE) break;
            if (catalog.size() == previousSize) {
                throw new IOException("Mobility Database pagination did not advance.");
            }
        }
        return catalog;
    }

    private static boolean overlapsProject(JsonNode feed, Bounds project) {
        JsonNode bbox = feed.path("latest_dataset").path("bounding_box");
        if (bbox.isMissingNode() || bbox.isNull()) bbox = feed.path("bounding_box");

        double south = bbox.path("minimum_latitude").asDouble(Double.NaN);
        double north = bbox.path("maximum_latitude").asDouble(Double.NaN);
        double west = bbox.path("minimum_longitude").asDouble(Double.NaN);
        double east = bbox.path("maximum_longitude").asDouble(Double.NaN);

        return south >= -90 && north <= 90 && south <= north
                && west >= -180 && east <= 180 && west <= east
                && south <= project.north && north >= project.south
                && west <= project.east && east >= project.west;
    }

    private String getAccessToken() throws IOException {
        byte[] body = JsonUtil.objectMapper.writeValueAsBytes(Map.of("refresh_token", refreshToken.strip()));
        JsonNode response = request("/tokens", null, body);
        String token = response == null ? "" : response.path("access_token").asText("");
        if (token.isBlank()) throw new IOException("Mobility Database did not return an access token.");
        return token;
    }

    private JsonNode request(String path, String accessToken, byte[] body) throws IOException {
        try (CloseableHttpURLConnection handle = new CloseableHttpURLConnection(new URL(api + path))) {
            HttpURLConnection connection = handle.getConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(30_000);
            connection.setRequestProperty("Accept", "application/json");
            if (accessToken != null) connection.setRequestProperty("Authorization", "Bearer " + accessToken);

            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
            }

            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                String operation = body == null ? "GTFS feeds" : "token";
                throw new IOException("Mobility Database " + operation + " endpoint returned HTTP " + status + ".");
            }
            try (InputStream input = connection.getInputStream()) {
                try {
                    return JsonUtil.objectMapper.readTree(input);
                } catch (JsonProcessingException e) {
                    // A malformed token response can contain credentials. Do not log the response body.
                    throw new IOException("Mobility Database returned invalid JSON.");
                }
            }
        }
    }

    private void applyCatalog(Project project, Map<String, JsonNode> catalog) {
        Map<String, FeedSource> byLocalId = new HashMap<>();
        Map<String, FeedSource> byCatalogId = new HashMap<>();
        Map<String, FeedSource> byOnestopId = new HashMap<>();
        Map<String, FeedSource> byUrl = new HashMap<>();
        for (FeedSource source : project.retrieveProjectFeedSources()) {
            byLocalId.put(source.id, source);
            ExternalFeedSourceProperty mobilityId = getProperty(source, RESOURCE_TYPE, FEED_ID);
            if (mobilityId != null) byCatalogId.putIfAbsent(mobilityId.value, source);
            ExternalFeedSourceProperty onestop = getProperty(source, "TRANSITLAND", "onestop_id");
            if (onestop != null) byOnestopId.putIfAbsent(onestop.value, source);
            if (source.url != null) byUrl.putIfAbsent(source.url.toExternalForm(), source);
        }

        for (Map.Entry<String, JsonNode> entry : catalog.entrySet()) {
            String id = entry.getKey();
            JsonNode feed = entry.getValue();
            String onestopId = transitlandId(feed);
            String localId = UUID.nameUUIDFromBytes(
                    (RESOURCE_TYPE + ":" + project.id + ":" + id).getBytes(StandardCharsets.UTF_8)).toString();
            FeedSource source = byCatalogId.get(id);
            if (source == null) source = byLocalId.get(localId);
            if (source == null && onestopId != null) {
                FeedSource transitlandSource = byOnestopId.get(onestopId);
                if (transitlandSource != null) {
                    if (getProperty(transitlandSource, RESOURCE_TYPE, FEED_ID) == null) {
                        saveProperty(transitlandSource, FEED_ID, id);
                    }
                    continue;
                }
            }

            JsonNode sourceInfo = feed.path("source_info");
            URL archive = publicUrl(feed.path("latest_dataset").path("hosted_url").asText(""));
            URL producer = sourceInfo.path("authentication_type").asInt(0) == 0
                    ? publicUrl(sourceInfo.path("producer_url").asText("")) : null;
            boolean unstable = sourceInfo.path("is_producer_url_unstable").asBoolean(false);
            URL url = producer != null && (!unstable || archive == null) ? producer : archive;
            if (url == null) continue;

            String urlText = url.toExternalForm();
            FeedSource urlOwner = byUrl.get(urlText);
            if (source == null) {
                // Leave manually managed sources and sources imported by another catalog intact.
                if (urlOwner != null || (producer != null && byUrl.containsKey(producer.toExternalForm()))
                        || (archive != null && byUrl.containsKey(archive.toExternalForm()))) continue;
                String name = feed.path("provider").asText("");
                if (name.isBlank()) name = feed.path("feed_name").asText("");
                source = new FeedSource(name.isBlank() ? id : name, project.id, FeedRetrievalMethod.FETCHED_AUTOMATICALLY);
                source.id = localId;
                source.url = url;
                Persistence.feedSources.create(source);
            }
            if (getProperty(source, RESOURCE_TYPE, FEED_ID) == null) saveProperty(source, FEED_ID, id);
            if (onestopId != null) saveProperty(source, TRANSITLAND_ONESTOP_ID, onestopId);

            String currentUrl = source.url == null ? null : source.url.toExternalForm();
            ExternalFeedSourceProperty previous = getProperty(source, RESOURCE_TYPE, IMPORTED_URL);
            if (previous != null && previous.value.equals(currentUrl) && !urlText.equals(currentUrl)
                    && urlOwner == null) {
                Persistence.feedSources.updateField(source.id, "url", url);
                if (byUrl.get(currentUrl) == source) byUrl.remove(currentUrl);
                currentUrl = urlText;
            }

            // Only own the URL for sources created by this importer.
            if (localId.equals(source.id) && urlText.equals(currentUrl)) {
                saveProperty(source, IMPORTED_URL, urlText);
                byUrl.putIfAbsent(urlText, source);
            }
        }
        LOG.info("Processed {} Mobility Database entries for project {}", catalog.size(), project.id);
    }

    private static String transitlandId(JsonNode feed) {
        for (JsonNode external : feed.path("external_ids")) {
            String id = external.path("external_id").asText("");
            if (id.startsWith("tld-f-")) return id.substring(4);
            String source = external.path("source").asText("").toLowerCase(Locale.ROOT);
            if (id.startsWith("f-") && ("tld".equals(source) || "transitland".equals(source)
                    || "transit.land".equals(source))) return id;
        }
        return null;
    }

    private static URL publicUrl(String value) {
        if (value.isBlank()) return null;
        try {
            URL url = new URL(value);
            if (("https".equals(url.getProtocol()) || "http".equals(url.getProtocol()))
                    && !url.getHost().isBlank() && url.getUserInfo() == null) return url;
        } catch (MalformedURLException ignored) {
            // Some catalog records lack a usable download link.
        }
        return null;
    }

    private static ExternalFeedSourceProperty getProperty(FeedSource source, String resource, String name) {
        return Persistence.externalFeedSourceProperties.getById(constructId(source, resource, name));
    }

    private void saveProperty(FeedSource source, String name, String value) {
        ExternalFeedSourceProperty existing = getProperty(source, RESOURCE_TYPE, name);
        if (existing == null) {
            Persistence.externalFeedSourceProperties.create(new ExternalFeedSourceProperty(source, RESOURCE_TYPE, name, value));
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
