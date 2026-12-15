package com.easyshell.server.hostsecurity.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/** H-1 admission request. Target generations are resolved by the server, never supplied here. */
@Data
public class HostSecurityScanCreateRequest {

    @NotBlank(message = "aiSessionId is required")
    @Size(max = 64, message = "aiSessionId is too long")
    private String aiSessionId;

    @NotBlank(message = "objective is required")
    @Size(max = 2000, message = "objective is too long")
    private String objective;

    @Size(max = 2000, message = "scope is too long")
    private String scope;

    /** Omitted to use the workspace default Agent. */
    @Size(max = 64)
    private String agentKey;

    private String provider;
    private String model;
    private String reasoningEffort;

    @NotEmpty(message = "targetAgentIds is required")
    @Size(max = 50, message = "at most 50 targets are allowed")
    private List<@NotBlank @Size(max = 64) String> targetAgentIds;
}
