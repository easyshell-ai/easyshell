package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;

import java.time.LocalDateTime;

/** Bounded scan list projection. Submission/request snapshots are detail-only. */
public record HostSecurityScanSummaryVO(
        Long id,
        HostSecurityScanType scanType,
        Long actorUserId,
        HostSecurityScanStatus status,
        String coverage,
        LocalDateTime createdAt,
        LocalDateTime startedAt,
        LocalDateTime finishedAt,
        long targetCount,
        long findingCount) {
}
