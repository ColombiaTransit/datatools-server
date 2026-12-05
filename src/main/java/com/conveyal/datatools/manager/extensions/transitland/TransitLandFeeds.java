package com.conveyal.datatools.manager.extensions.transitland;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class TransitLandFeeds {
    @JsonProperty
    List<TransitLandFeed> feeds;

    @JsonProperty
    Meta meta;

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class Meta {
        @JsonProperty
        String next;
    }
}
