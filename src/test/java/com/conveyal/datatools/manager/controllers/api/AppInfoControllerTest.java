package com.conveyal.datatools.manager.controllers.api;

import com.conveyal.datatools.DatatoolsTest;
import com.conveyal.datatools.UnitTest;
import com.conveyal.datatools.manager.DataManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertNotNull;

public class AppInfoControllerTest extends UnitTest {
    /**
     * Prepare and start a testing-specific web server
     */
    @BeforeAll
    public static void setUp() throws Exception {
        // start server if it isn't already running
        DatatoolsTest.setUp();
    }

    /**
     * Make sure the app info endpoint can load and return expected data.
     */
    @Test
    public void canReturnAppInfo() throws IOException {
        String jsonString = given()
            .port(DataManager.PORT)
            .get("/api/manager/public/appinfo")
            .then()
            .statusCode(200)
            .extract().response().asString();

        Properties buildProperties = new Properties();
        try (InputStream input = DataManager.class.getClassLoader().getResourceAsStream(".properties")) {
            assertNotNull(input, "Missing build metadata");
            buildProperties.load(input);
        }
        String expectedRepoUrl = buildProperties.getProperty("repo_url");
        assertNotNull(expectedRepoUrl, "Missing repo_url in build metadata");

        ObjectMapper mapper = new ObjectMapper();
        JsonNode json = mapper.readTree(jsonString);
        assertThat(json.path("repoUrl").asText(), equalTo(expectedRepoUrl));
        assertThat(json.get("commit").asText().length(), equalTo(40));
    }
}
