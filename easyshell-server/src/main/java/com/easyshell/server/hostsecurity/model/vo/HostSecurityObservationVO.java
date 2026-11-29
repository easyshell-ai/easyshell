package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;

import java.time.LocalDateTime;

public record HostSecurityObservationVO(
        Long id,
        Long scanId,
        HostSecurityObservationSource source,
        String taskId,
        String jobId,
        String sessionId,
        String toolCallId,
        String evidenceSummary,
        LocalDateTime observedAt,
        LocalDateTime receivedAt,
        boolean late,
        Long findingRevision,
        Integer resultCode,
        LocalDateTime createdAt) {

    public static HostSecurityObservationVO from(HostSecurityObservation observation) {
        return new HostSecurityObservationVO(observation.getId(), observation.getScanId(),
                observation.getSource(), observation.getTaskId(), observation.getJobId(),
                observation.getSessionId(), observation.getToolCallId(), observation.getEvidenceSummary(),
                observation.getObservedAt(), observation.getReceivedAt(), observation.isLate(),
                observation.getFindingRevision(), observation.getResultCode(), observation.getCreatedAt());
    }
}
