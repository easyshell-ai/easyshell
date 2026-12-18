package com.easyshell.server.model.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class AgentHeartbeatRequest {

    @NotBlank(message = "agentId is required")
    private String agentId;

    private Double cpuUsage;
    private Double memUsage;
    private Double diskUsage;

    /** Older Agents omit the entire sample envelope. Generation comes from authentication. */
    @Size(max = 64)
    private String sampleId;
    @Size(max = 40)
    private String sampledAt;
    private Boolean cpuValid;
    private Boolean memValid;
    private Boolean diskValid;

    /** Optional diagnostic snapshot; older Agents omit it. */
    @Valid
    private AgentRuntimeReport runtime;
}
