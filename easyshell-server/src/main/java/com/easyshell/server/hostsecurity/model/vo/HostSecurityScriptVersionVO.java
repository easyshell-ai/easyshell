package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityScriptVersion;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;

/** Metadata only; list responses never carry the script body. */
public record HostSecurityScriptVersionVO(
        Long id,
        Long findingId,
        HostSecurityScriptKind kind,
        Integer version,
        String sha256,
        String purpose,
        String preconditions,
        String impact,
        HostSecurityScriptCoverage coverage,
        JsonNode resultContract,
        boolean active,
        Long createdBy,
        LocalDateTime createdAt) {

    public static HostSecurityScriptVersionVO from(HostSecurityScriptVersion version, JsonNode contract) {
        return new HostSecurityScriptVersionVO(version.getId(), version.getFindingId(), version.getKind(),
                version.getVersion(), version.getSha256(), version.getPurpose(), version.getPreconditions(),
                version.getImpact(), version.getCoverage(), contract, version.isActive(),
                version.getCreatedBy(), version.getCreatedAt());
    }
}
