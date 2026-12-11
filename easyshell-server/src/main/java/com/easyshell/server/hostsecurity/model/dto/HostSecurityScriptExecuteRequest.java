package com.easyshell.server.hostsecurity.model.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * Execution only selects the already fixed version in the URL. Target host and generation are
 * resolved from the finding; they are deliberately not request parameters.
 */
@Data
public class HostSecurityScriptExecuteRequest {

    /** Optional preview hash. On mismatch, stop before dispatch and ask the user to preview the changed content again. */
    @Pattern(regexp = "^[0-9a-fA-F]{64}$", message = "expectedSha256 must be a SHA-256 hex digest")
    private String expectedSha256;

    @Size(max = 500, message = "note is too long")
    private String note;
}
