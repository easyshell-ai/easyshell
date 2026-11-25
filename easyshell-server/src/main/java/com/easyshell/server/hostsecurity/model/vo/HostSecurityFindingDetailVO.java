package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Builder;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Finding detail contract. verification/remediation/references are nullable so LOW+INFORMATION
 * findings without scripts or external links remain first-class records.
 */
@Builder
public record HostSecurityFindingDetailVO(
        Long id,
        String fingerprint,
        String agentId,
        Long generation,
        String hostname,
        String hostIp,
        Boolean hostOnline,
        Boolean generationCurrent,
        String assetKey,
        String location,
        HostSecuritySeverity severity,
        HostSecurityFindingType type,
        HostSecurityConfidence confidence,
        HostSecurityDisposition disposition,
        String title,
        String description,
        String attackScenario,
        String severityRationale,
        JsonNode verification,
        JsonNode remediation,
        JsonNode references,
        LocalDateTime firstSeenAt,
        LocalDateTime lastSeenAt,
        LocalDateTime resolvedAt,
        LocalDateTime acceptedUntil,
        Long createdBy,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        Long version,
        List<HostSecurityObservationVO> observations,
        List<HostSecurityStateEventVO> stateEvents) {
}
