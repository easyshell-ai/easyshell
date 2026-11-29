package com.easyshell.server.hostsecurity.model.dto;

import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;

import java.util.List;
import java.util.Map;

/**
 * Server-side command used by Lane B's AI finding tool. actorUserId and scanId come from the
 * bound session/scan, agentId selects one frozen target, and generation is resolved server-side.
 * evidenceTaskId is optional for no-script informational findings; when present it must be a
 * completed task target snapshot containing that exact generation.
 */
public record HostSecurityFindingCommand(
        Long actorUserId,
        Long scanId,
        String agentId,
        String title,
        String description,
        HostSecuritySeverity severity,
        HostSecurityFindingType type,
        HostSecurityConfidence confidence,
        String assetKey,
        String location,
        String attackScenario,
        String severityRationale,
        List<HostSecurityReference> references,
        Map<String, Object> verification,
        Map<String, Object> remediation,
        String evidenceTaskId,
        String jobId,
        String evidenceSummary,
        String toolCallId,
        Integer resultCode,
        HostSecurityObservationSource source) {

    public HostSecurityFindingCommand(
            Long actorUserId,
            Long scanId,
            String agentId,
            String title,
            String description,
            HostSecuritySeverity severity,
            HostSecurityFindingType type,
            HostSecurityConfidence confidence,
            String assetKey,
            String location,
            String attackScenario,
            List<HostSecurityReference> references,
            Map<String, Object> verification,
            Map<String, Object> remediation,
            String evidenceTaskId,
            String jobId,
            String evidenceSummary,
            String toolCallId,
            Integer resultCode,
            HostSecurityObservationSource source) {
        this(actorUserId, scanId, agentId, title, description, severity, type, confidence,
                assetKey, location, attackScenario, null, references, verification, remediation,
                evidenceTaskId, jobId, evidenceSummary, toolCallId, resultCode, source);
    }
}
