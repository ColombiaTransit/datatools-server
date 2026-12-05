package com.conveyal.datatools.manager.extensions.transitland;

import com.conveyal.datatools.DatatoolsTest;
import com.conveyal.datatools.UnitTest;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransitLandFeedResourceTest extends UnitTest {
    private static final String PATH = "/api/v2/rest/feeds";
    private static final String FIRST_URL = "https://example.test/first.zip";
    private static final String MANUAL_URL = "https://example.test/manual.zip";
    private WireMockServer catalog;
    private String catalogUrl;
    private Project project;
    private TransitLandFeedResource resource;

    @BeforeAll
    static void startDataTools() throws IOException {
        DatatoolsTest.setUp();
    }

    @BeforeEach
    void setUp() {
        catalog = new WireMockServer(options().dynamicPort());
        catalog.start();
        catalogUrl = "http://localhost:" + catalog.port() + PATH;
        resource = new TransitLandFeedResource(catalogUrl, "sample-key");
        project = new Project();
        project.bounds = new Bounds(new Rectangle2D.Double(-76, 10, 1, 1));
        Persistence.projects.create(project);
    }

    @AfterEach
    void cleanUp() {
        if (catalog != null) catalog.stop();
        if (project != null) project.delete();
    }

    @Test
    void importsPagesAndKeepsExistingManualFeedsOnResync() throws IOException {
        FeedSource manual = new FeedSource("Manually managed");
        manual.projectId = project.id;
        manual.url = new URL(MANUAL_URL);
        Persistence.feedSources.create(manual);

        String next = catalogUrl + "?spec=gtfs&after=5";
        stubFirstPage("{\"feeds\":[" + feed("f-first", FIRST_URL, "GTFS") + "],\"meta\":{\"next\":\"" + next + "\"}}");
        catalog.stubFor(get(urlPathEqualTo(PATH))
                .withHeader("apikey", equalTo("sample-key"))
                .withQueryParam("after", equalTo("5"))
                .willReturn(okJson("{\"feeds\":["
                        + feed("f-first", FIRST_URL, "GTFS") + ","
                        + feed("f-second", "https://example.test/second.zip", "GTFS") + ","
                        + feed("f-manual", MANUAL_URL, "GTFS") + ","
                        + feed("f-rt", "https://example.test/rt", "GTFS_RT") + ","
                        + feed("f-empty", "", "GTFS") + "]}")));

        resource.importFeedsForProject(project, null);
        assertEquals(3, project.retrieveProjectFeedSources().size());
        FeedSource imported = findByUrl(FIRST_URL);
        String idProperty = ExternalFeedSourceProperty.constructId(imported, "TRANSITLAND", "onestop_id");
        assertEquals("f-first", Persistence.externalFeedSourceProperties.getById(idProperty).value);
        assertEquals(manual.id, findByUrl(MANUAL_URL).id);

        resource.importFeedsForProject(project, null);
        assertEquals(3, project.retrieveProjectFeedSources().size());
        assertEquals(imported.id, findByUrl(FIRST_URL).id);

        catalog.resetAll();
        String newUrl = "https://example.test/updated.zip";
        stubFirstPage("{\"feeds\":[" + feed("f-first", newUrl, "GTFS") + "]}");
        resource.importFeedsForProject(project, null);
        assertEquals(imported.id, findByUrl(newUrl).id);

        String customUrl = "https://example.test/custom.zip";
        Persistence.feedSources.updateField(imported.id, "url", new URL(customUrl));
        resource.importFeedsForProject(project, null);
        assertEquals(imported.id, findByUrl(customUrl).id);
    }

    @Test
    void leavesTheProjectUntouchedWhenALaterPageFails() {
        String next = catalogUrl + "?after=5";
        stubFirstPage("{\"feeds\":[" + feed("f-first", FIRST_URL, "GTFS") + "],\"meta\":{\"next\":\"" + next + "\"}}");
        catalog.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("after", equalTo("5"))
                .willReturn(aResponse().withStatus(503)));

        assertThrows(IOException.class, () -> resource.importFeedsForProject(project, null));
        assertTrue(project.retrieveProjectFeedSources().isEmpty());
    }

    @Test
    void skipsFeedAlreadyImportedFromMobilityDatabase() throws IOException {
        FeedSource imported = new FeedSource("Imported from Mobility Database");
        imported.projectId = project.id;
        imported.url = new URL(MANUAL_URL);
        Persistence.feedSources.create(imported);
        Persistence.externalFeedSourceProperties.create(
                new ExternalFeedSourceProperty(imported, "MOBILITYDATABASE", "transitland_onestop_id", "f-linked"));

        stubFirstPage("{\"feeds\":[" + feed("f-linked", FIRST_URL, "GTFS") + "]}");
        resource.importFeedsForProject(project, null);

        assertEquals(1, project.retrieveProjectFeedSources().size());
        assertEquals(imported.id, findByUrl(MANUAL_URL).id);
    }

    private void stubFirstPage(String response) {
        catalog.stubFor(get(urlPathEqualTo(PATH))
                .withHeader("apikey", equalTo("sample-key"))
                .withQueryParam("spec", equalTo("gtfs"))
                .withQueryParam("bbox", equalTo("-76.000000,10.000000,-75.000000,11.000000"))
                .willReturn(okJson(response)));
    }

    private FeedSource findByUrl(String url) {
        return project.retrieveProjectFeedSources().stream().filter(source -> url.equals(source.url.toExternalForm())).findFirst().orElseThrow();
    }

    private static String feed(String id, String url, String spec) {
        return String.format("{\"onestop_id\":\"%s\",\"spec\":\"%s\",\"urls\":{\"static_current\":\"%s\"}}", id, spec, url);
    }
}
