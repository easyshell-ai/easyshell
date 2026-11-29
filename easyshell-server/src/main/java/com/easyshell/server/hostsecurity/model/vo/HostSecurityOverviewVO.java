package com.easyshell.server.hostsecurity.model.vo;

import java.util.Map;

/** Dashboard totals. Every enum key is present so the UI can show LOW/INFORMATION normally. */
public record HostSecurityOverviewVO(
        long totalFindings,
        long unresolvedFindings,
        long activeScans,
        Map<String, Long> bySeverity,
        Map<String, Long> byDisposition) {
}
