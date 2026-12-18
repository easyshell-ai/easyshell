package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.service.HostSecurityProgress;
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
        String aiRunId,
        String aiTurnId,
        String firstAiRunId,
        String firstAiTurnId,
        HostSecurityScanStatus status,
        HostSecurityLaunchState launchState,
        boolean canStart,
        boolean canStop,
        boolean canResume,
        String coverage,
        String objective,
        String scope,
        String aiSummary,
        JsonNode requestSnapshot,
        JsonNode definitionSnapshot,
        List<HostSecurityScanTargetVO> targets,
        long findingCount,
        long observationCount,
        Long scheduledTaskId,
        String occurrenceId,
        String reportState,
        String notificationState,
        HostSecurityProgress.Step latestStep,
        HostSecurityProgress.Waiting waiting,
        int inFlightTasks,
        LocalDateTime createdAt,
        LocalDateTime startedAt,
        LocalDateTime finishedAt,
        LocalDateTime updatedAt,
        Long version) {
}
