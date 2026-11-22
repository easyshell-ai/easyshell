package com.easyshell.server.hostsecurity.model.dto;

import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.Map;

/**
 * Create one immutable script version. The server computes sha256; callers cannot supply it.
 * coverage=FINDING permits an automatic RESOLVED, coverage=SYMPTOM only requests review.
 */
@Data
public class HostSecurityScriptVersionCreateRequest {

    @NotNull(message = "kind is required")
    private HostSecurityScriptKind kind;

    @NotBlank(message = "content is required")
    private String content;

    @Size(max = 2000, message = "purpose is too long")
    private String purpose;

    @Size(max = 16000, message = "preconditions are too long")
    private String preconditions;

    @Size(max = 16000, message = "impact is too long")
    private String impact;

    @NotNull(message = "coverage is required")
    private HostSecurityScriptCoverage coverage;

    /** Optional 0/1/2 outcome explanations. Stored as JSON, never executed. */
    private Map<String, Object> resultContract;
}
