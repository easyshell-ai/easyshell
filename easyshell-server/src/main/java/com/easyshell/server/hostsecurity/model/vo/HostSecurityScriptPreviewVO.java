package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Preview of exactly the fixed content. The body is masked by SensitiveDataFilter; the hash
 * always describes the stored unmasked bytes so a later execution can be reconciled.
 */
public record HostSecurityScriptPreviewVO(
        Long versionId,
        Long findingId,
        HostSecurityScriptKind kind,
        Integer version,
        String sha256,
        HostSecurityScriptCoverage coverage,
        String purpose,
        String preconditions,
        String impact,
        String content,
        JsonNode resultContract,
        boolean active) {
}
