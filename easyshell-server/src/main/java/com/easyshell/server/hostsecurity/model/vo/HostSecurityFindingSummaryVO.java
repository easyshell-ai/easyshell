package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;

import java.time.LocalDateTime;

/** List projection; full description/evidence is only in the detail response. */
public record HostSecurityFindingSummaryVO(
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
        LocalDateTime firstSeenAt,
        LocalDateTime lastSeenAt,
        LocalDateTime resolvedAt,
        LocalDateTime acceptedUntil,
        Long version) {

    public HostSecurityFindingSummaryVO(Long id, String fingerprint, String agentId, Long generation,
                                        String assetKey, String location, HostSecuritySeverity severity,
                                        HostSecurityFindingType type, HostSecurityConfidence confidence,
                                        HostSecurityDisposition disposition, String title,
                                        LocalDateTime firstSeenAt, LocalDateTime lastSeenAt,
                                        LocalDateTime resolvedAt, LocalDateTime acceptedUntil, Long version) {
        this(id, fingerprint, agentId, generation, null, null, null, null, assetKey, location,
                severity, type, confidence, disposition, title, firstSeenAt, lastSeenAt,
                resolvedAt, acceptedUntil, version);
    }

    public static HostSecurityFindingSummaryVO from(HostSecurityFinding finding) {
        return from(finding, null, null, null, null);
    }

    public static HostSecurityFindingSummaryVO from(HostSecurityFinding finding,
                                                    String hostname,
                                                    String hostIp,
                                                    Boolean hostOnline,
                                                    Boolean generationCurrent) {
        return new HostSecurityFindingSummaryVO(
                finding.getId(),
                finding.getFingerprint(),
                finding.getAgentId(),
                finding.getGeneration(),
                hostname,
                hostIp,
                hostOnline,
                generationCurrent,
                finding.getAssetKey(),
                finding.getLocation(),
                finding.getSeverity(),
                finding.getType(),
                finding.getConfidence(),
                finding.getDisposition(),
                finding.getTitle(),
                finding.getFirstSeenAt(),
                finding.getLastSeenAt(),
                finding.getResolvedAt(),
                finding.getAcceptedUntil(),
                finding.getVersion());
    }
}
