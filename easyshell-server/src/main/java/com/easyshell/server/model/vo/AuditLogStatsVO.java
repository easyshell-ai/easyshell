package com.easyshell.server.model.vo;

import java.util.List;

/** Aggregate facts for the audit console; counts are server-side, never derived from one page. */
public record AuditLogStatsVO(
        long total,
        long success,
        long failed,
        long today,
        long uniqueUsers,
        List<Bucket> topActions,
        List<Bucket> topResources) {

    public record Bucket(String key, long count) { }

    public static AuditLogStatsVO empty() {
        return new AuditLogStatsVO(0, 0, 0, 0, 0, List.of(), List.of());
    }
}
