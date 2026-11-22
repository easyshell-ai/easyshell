package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Builder;

import java.time.LocalDateTime;
import java.util.List;

/** Scan detail contract for Lane B/C. No submission digest or server secret is exposed. */
@Builder
public record HostSecurityScanVO(
        Long id,
        HostSecurityScanType scanType,
        Long actorUserId,
        String aiSessionId,
        HostSecurityScanStatus status,
        String coverage,
        JsonNode requestSnapshot,
        JsonNode definitionSnapshot,
        List<HostSecurityScanTargetVO> targets,
        long findingCount,
        long observationCount,
        Long scheduledTaskId,
        String occurrenceId,
        String reportState,
        String notificationState,
        LocalDateTime createdAt,
        LocalDateTime startedAt,
        LocalDateTime finishedAt,
        Long version) {
}
