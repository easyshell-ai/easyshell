package com.easyshell.server.model.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * Diagnostic runtime snapshot reported by an Agent. Every field is bounded and optional so
 * older Agents remain compatible. It must never contain tokens, private keys or registration
 * secrets; authorization never trusts these values.
 */
@Data
public class AgentRuntimeReport {

    @Size(max = 32) private String agentVersion;
    @Size(max = 64) private String buildCommit;
    @Size(max = 64) private String buildTime;
    @Size(max = 32) private String goVersion;
    @Min(1) @Max(1000) private Integer protocolVersion;

    @Pattern(regexp = "legacy|bound") private String authMode;

    @Size(max = 512) private String serverUrl;
    @Size(max = 512) private String identityServerUrl;

    @Min(1) @Max(86400) private Integer heartbeatInterval;
    @Min(1) @Max(86400) private Integer metricsInterval;
    @Pattern(regexp = "debug|info|warn|error") private String logLevel;

    @Size(max = 512) private String fileRoot;
    private Boolean fileReadOnly;
    @Min(0) @Max(1_000_000) private Integer fileMaxSizeMb;
    @Min(1) @Max(1_000_000) private Integer fileMaxListEntries;
    private Boolean allowSystemRoot;

    @Pattern(regexp = "[a-f0-9]{64}") private String configHash;
    @Size(max = 64) private String configAppliedAt;
    @Min(0) private Long uptimeSeconds;
    /** Linux host uptime; used only as reboot evidence, never for authorization. */
    @Min(0) private Long hostUptimeSeconds;

    @Size(max = 32) private List<@Size(max = 64) String> capabilities;
}
