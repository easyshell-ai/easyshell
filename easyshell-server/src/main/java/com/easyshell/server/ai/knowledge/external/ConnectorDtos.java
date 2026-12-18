package com.easyshell.server.ai.knowledge.external;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public final class ConnectorDtos {
    private ConnectorDtos() { }

    public record Save(String name, String description, String type, String endpoint, String datasetId,
                       String auth, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String secret,
                       ConnectorFormat.Mapping mapping, boolean sharedDataset, boolean modelUse, Long version) {
        @Override public String toString() { return "Save[version=" + version + "]"; }
    }

    public record Version(long version) { }
    public record Automatic(long version, Boolean automatic, List<String> terms) { }
    public record Trial(long version, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String query) {
        @Override public String toString() { return "Trial[version=" + version + "]"; }
    }

    public record View(String id, long version, String name, String description, String type, String endpoint,
                       String datasetId, String auth, boolean secretConfigured, ConnectorFormat.Mapping mapping,
                       boolean enabled, boolean automatic, List<String> terms, boolean trialPassed,
                       String lastTrialAt, Long latencyMs, String failure) { }

    public record Available(String selection, String name, String description) {
        @JsonProperty("queryIds")
        public List<String> queryIds() { return ExternalQuery.ids(); }
    }
    public record Preview(String title, String snippet, boolean complete) {
        @Override public String toString() { return "Preview[complete=" + complete + "]"; }
    }
    public record TrialResult(View connector, List<Preview> items, boolean truncated) { }
}
