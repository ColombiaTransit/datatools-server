package com.conveyal.datatools.manager.extensions.mobilitydatabase;

import com.conveyal.datatools.DatatoolsTest;
import com.conveyal.datatools.UnitTest;
import com.conveyal.datatools.manager.extensions.CatalogConfigurationException;
import com.conveyal.datatools.manager.models.Bounds;
import com.conveyal.datatools.manager.models.ExternalFeedSourceProperty;
import com.conveyal.datatools.manager.models.FeedSource;
import com.conveyal.datatools.manager.models.Project;
import com.conveyal.datatools.manager.persistence.Persistence;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.net.URL;
import java.util.Collections;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobilityDatabaseFeedResourceTest extends UnitTest {
    private static final String FEEDS = "/v1/gtfs_feeds";
    private static final String ARCHIVE = "https://example.test/first.zip";
    private static final String LOCAL_BOUNDS =
            "{\"minimum_latitude\":10.2,\"maximum_latitude\":11.2,"
                    + "\"minimum_longitude\":-75.8,\"maximum_longitude\":-74.8}";
    private WireMockServer catalog;
    private MobilityDatabaseFeedResource resource;
    private Project project;

    @BeforeAll
    static void startDataTools() throws IOException {
        DatatoolsTest.setUp();
    }

    @BeforeEach
    void setUp() {
        catalog = new WireMockServer(options().dynamicPort());
        catalog.start();
        resource = new MobilityDatabaseFeedResource("http://localhost:" + catalog.port() + "/v1", "sample-refresh");
        catalog.stubFor(post(urlPathEqualTo("/v1/tokens"))
                .withRequestBody(equalToJson("{\"refresh_token\":\"sample-refresh\"}"))
                .willReturn(okJson("{\"access_token\":\"sample-access\"}")));

        project = new Project();
        project.bounds = new Bounds(new Rectangle2D.Double(-76, 10, 1, 1));
        Persistence.projects.create(project);
        stubPage(0, "completely_enclosed", "[]");
    }

    @AfterEach
    void cleanUp() {
        if (catalog != null) catalog.stop();
        if (project != null) project.delete();
    }

    @Test
    void reportsMissingRefreshTokenBeforeContactingCatalog() {
        String api = "http://localhost:" + catalog.port() + "/v1";
        for (String token : new String[]{null, "", " "}) {
            MobilityDatabaseFeedResource unconfigured = new MobilityDatabaseFeedResource(api, token);
            CatalogConfigurationException error = assertThrows(CatalogConfigurationException.class,
                    () -> unconfigured.importFeedsForProject(project, null));
            assertTrue(error.getMessage().contains("MOBILITY_DATABASE_REFRESH_TOKEN"));
        }
        assertTrue(catalog.getAllServeEvents().isEmpty());
        assertTrue(project.retrieveProjectFeedSources().isEmpty());
    }

    @Test
    void importsPagesAndRefreshesTheArchiveWithoutOverwritingManualEdits() throws IOException {
        String producer = "https://example.test/source.zip";
        String archiveFeed = feed("mdb-1", producer, ARCHIVE, true);
        stubPage(0, "[" + String.join(",", Collections.nCopies(100, archiveFeed)) + "]");
        stubPage(100, "[" + feed("mdb-2", producer, "", false) + "]");

        resource.importFeedsForProject(project, null);
        assertEquals(2, project.retrieveProjectFeedSources().size());
        FeedSource imported = findByUrl(ARCHIVE);
        assertEquals("mdb-1", mobilityId(imported));
        assertEquals("mdb-2", mobilityId(findByUrl(producer)));

        resource.importFeedsForProject(project, null);
        assertEquals(2, project.retrieveProjectFeedSources().size());
        assertEquals(imported.id, findByUrl(ARCHIVE).id);

        String updatedArchive = "https://example.test/latest.zip";
        stubPage(0, "[" + feed("mdb-1", producer, updatedArchive, true) + "]");
        resource.importFeedsForProject(project, null);
        assertEquals(imported.id, findByUrl(updatedArchive).id);

        String manualUrl = "https://example.test/manual.zip";
        Persistence.feedSources.updateField(imported.id, "url", new URL(manualUrl));
        resource.importFeedsForProject(project, null);
        assertEquals(imported.id, findByUrl(manualUrl).id);
    }

    @Test
    void linksExistingTransitlandSourceWithoutReplacingItsUrl() throws IOException {
        String sourceUrl = "https://example.test/transitland.zip";
        FeedSource source = new FeedSource("Imported from Transitland");
        source.projectId = project.id;
        source.url = new URL(sourceUrl);
        Persistence.feedSources.create(source);
        Persistence.externalFeedSourceProperties.create(
                new ExternalFeedSourceProperty(source, "TRANSITLAND", "onestop_id", "f-test-transit"));
        stubPage(0, "[{\"id\":\"mdb-3358\",\"provider\":\"TransMilenio\","
                + "\"source_info\":{\"producer_url\":\"https://example.test/different.zip\"},"
                + "\"bounding_box\":" + LOCAL_BOUNDS + ","
                + "\"external_ids\":[{\"source\":\"tld\",\"external_id\":\"tld-f-test-transit\"}]}]");

        resource.importFeedsForProject(project, null);
        resource.importFeedsForProject(project, null);
        assertEquals(1, project.retrieveProjectFeedSources().size());
        assertEquals(source.id, findByUrl(sourceUrl).id);
        assertEquals("mdb-3358", mobilityId(source));
    }

    @Test
    void skipsUnverifiedCatalogMatchesAndContinuesPastAnOutOfAreaPage() throws IOException {
        String farAwayBounds = "{\"minimum_latitude\":25.9,\"maximum_latitude\":26.1,"
                + "\"minimum_longitude\":-97.6,\"maximum_longitude\":-97.3}";
        String wrongLatitudeBounds = "{\"minimum_latitude\":25.9,\"maximum_latitude\":26.1,"
                + "\"minimum_longitude\":-75.9,\"maximum_longitude\":-75.1}";
        String outside = feed("mdb-us", "https://example.test/outside.zip", "", false)
                .replace(LOCAL_BOUNDS, farAwayBounds);
        stubPage(0, "[" + String.join(",", Collections.nCopies(100, outside)) + "]");
        String overlapsLongitudeOnly = feed("mdb-other", "https://example.test/other.zip", "", false)
                .replace(LOCAL_BOUNDS, wrongLatitudeBounds);
        String missingBounds = feed("mdb-missing", "https://example.test/missing.zip", "", false)
                .replace(LOCAL_BOUNDS, "null");
        stubPage(100, "[" + overlapsLongitudeOnly + "," + missingBounds + "]");
        String contained = feed("mdb-local", ARCHIVE, "", false)
                .replace(LOCAL_BOUNDS, "{\"minimum_latitude\":10.2,\"maximum_latitude\":10.8,"
                        + "\"minimum_longitude\":-75.8,\"maximum_longitude\":-75.2}");
        stubPage(0, "completely_enclosed", "[" + contained + "]");

        resource.importFeedsForProject(project, null);

        assertEquals(1, project.retrieveProjectFeedSources().size());
        assertEquals("mdb-local", mobilityId(findByUrl(ARCHIVE)));
    }

    @Test
    void leavesTheProjectUntouchedWhenALaterPageFails() {
        String first = feed("mdb-1", ARCHIVE, "", false);
        stubPage(0, "[" + String.join(",", Collections.nCopies(100, first)) + "]");
        catalog.stubFor(get(urlPathEqualTo(FEEDS)).withQueryParam("offset", equalTo("100"))
                .willReturn(aResponse().withStatus(503)));

        assertThrows(IOException.class, () -> resource.importFeedsForProject(project, null));
        assertTrue(project.retrieveProjectFeedSources().isEmpty());
    }

    private void stubPage(int offset, String response) {
        stubPage(offset, "partially_enclosed", response);
    }

    private void stubPage(int offset, String method, String response) {
        catalog.stubFor(get(urlPathEqualTo(FEEDS))
                .withHeader("Authorization", equalTo("Bearer sample-access"))
                .withQueryParam("status", equalTo("active"))
                .withQueryParam("limit", equalTo("100"))
                .withQueryParam("offset", equalTo(Integer.toString(offset)))
                .withQueryParam("dataset_latitudes", equalTo("10.000000,11.000000"))
                .withQueryParam("dataset_longitudes", equalTo("-76.000000,-75.000000"))
                .withQueryParam("bounding_filter_method", equalTo(method))
                .willReturn(okJson(response)));
    }

    private FeedSource findByUrl(String url) {
        return project.retrieveProjectFeedSources().stream()
                .filter(source -> url.equals(source.url.toExternalForm())).findFirst().orElseThrow();
    }

    private static String mobilityId(FeedSource source) {
        String key = ExternalFeedSourceProperty.constructId(source, "MOBILITYDATABASE", "id");
        return Persistence.externalFeedSourceProperties.getById(key).value;
    }

    private static String feed(String id, String producer, String archive, boolean unstable) {
        return String.format("{\"id\":\"%s\",\"provider\":\"Catalog feed\","
                        + "\"source_info\":{\"producer_url\":\"%s\",\"is_producer_url_unstable\":%b},"
                        + "\"latest_dataset\":{\"hosted_url\":\"%s\",\"bounding_box\":%s}}",
                id, producer, unstable, archive, LOCAL_BOUNDS);
    }
}
