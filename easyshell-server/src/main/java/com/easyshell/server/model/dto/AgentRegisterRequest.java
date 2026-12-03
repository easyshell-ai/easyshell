package com.easyshell.server.model.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class AgentRegisterRequest {

    @NotBlank(message = "agentId is required")
    private String agentId;

    @NotBlank(message = "hostname is required")
    private String hostname;

    @NotBlank(message = "ip is required")
    private String ip;

    private String os;
    private String arch;
    private String kernel;
    private String cpuModel;
    private Integer cpuCores;
    private Long memTotal;
    private String agentVersion;

    /** Install-specific random proof, delivered only over pinned SSH/SFTP. Never log. */
    @lombok.ToString.Exclude
    private String installationProof;

    @lombok.ToString.Exclude
    private String reconnectProof;

    /**
     * Only honoured when the caller is an authenticated user account. Agent credentials must
     * not be able to resurrect a host that was deleted from the console.
     */
    private Boolean reactivate;
}
