package com.easyshell.server.model.vo;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

public record ClassificationPreviewVO(
        String template, Instant evaluatedAt, long membershipRevision, Counts counts,
        List<Item> items, int page, int size, int total) {

    public enum Template {
        UBUNTU, MYSQL_SYSTEM_PACKAGE
    }

    public enum Decision {
        MATCH, MISS, UNKNOWN
    }

    public enum Reason {
        DISTRIBUTION_UBUNTU, DISTRIBUTION_OTHER, MYSQL_SERVER_INSTALLED, MYSQL_SERVER_NOT_INSTALLED,
        EVIDENCE_UNAVAILABLE, EVIDENCE_STALE, SOURCE_UNSUPPORTED
    }

    public enum Source {
        OS_RELEASE, DPKG
    }

    public record Counts(int match, int miss, int unknown, int members) {
    }

    public record Item(String agentId, String hostname, long generation, boolean member,
                       Decision decision, String reason, @JsonInclude(JsonInclude.Include.NON_NULL) String source,
                       Instant observedAt) {
    }
}
