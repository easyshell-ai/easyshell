package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.service.HostSecurityProgress;

import java.time.LocalDateTime;
import java.util.List;

/** Bounded scan list projection. Full submission/definition snapshots stay detail-only. */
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
        long findingCount,
        String aiSessionId,
        String aiRunId,
        String objective,
        HostSecurityLaunchState launchState,
        boolean canStart,
        boolean canStop,
        Long scheduledTaskId,
        String reportState,
        LocalDateTime updatedAt,
        HostSecurityProgress.Step latestStep,
        HostSecurityProgress.Waiting waiting,
        List<HostSecurityScanTargetBriefVO> targets) {

    public HostSecurityScanSummaryVO(Long id, HostSecurityScanType scanType, Long actorUserId,
                                     HostSecurityScanStatus status, String coverage,
                                     LocalDateTime createdAt, LocalDateTime startedAt,
                                     LocalDateTime finishedAt, long targetCount, long findingCount) {
        this(id, scanType, actorUserId, status, coverage, createdAt, startedAt, finishedAt,
                targetCount, findingCount, null, null, null,
                status == HostSecurityScanStatus.PENDING
                        ? HostSecurityLaunchState.NOT_STARTED : HostSecurityLaunchState.STARTED,
                false, false, null, null, finishedAt != null ? finishedAt : createdAt,
                null, null, List.of());
    }
}
