package com.conveyal.datatools.manager.extensions.transitland;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Fields required to import a static feed from the Transitland v2 catalog. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class TransitLandFeed {
    @JsonProperty("onestop_id")
    String onestopId;

    @JsonProperty
    String name;

    @JsonProperty
    String spec;

    @JsonProperty
    Urls urls;

    @JsonProperty
    Authorization authorization;

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class Urls {
        @JsonProperty("static_current")
        String staticCurrent;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class Authorization {
        @JsonProperty
        String type;
    }
}
