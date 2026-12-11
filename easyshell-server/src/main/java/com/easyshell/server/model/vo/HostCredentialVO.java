package com.easyshell.server.model.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class HostCredentialVO {
    private Long id;
    private String ip;
    private Integer sshPort;
    private String sshUsername;
    private String authType;

    /** Legacy field (credential.hostName). Explicit naming prevents Jackson from conflating it with hostname. */
    @JsonProperty("hostName")
    private String hostName;

    public String getHostName() {
        return hostName;
    }

    public void setHostName(String hostName) {
        this.hostName = hostName;
    }

    private String agentId;
    private String provisionStatus;
    private String provisionLog;
    private String errorMessage;
    private String createdAt;
    private String updatedAt;
    private String latestAttemptId;
    private String latestAttemptOperation;
    private String attemptSummary;
    private Boolean archived;
    private String queueErrorCode;
    private Long targetRevision;
    private Long eligibleRevision;
    private String inspectedAt;
    /** True only when a unique, proven managed installation can be reinstalled/uninstalled. */
    private Boolean managedInstallAvailable;
    private String bootstrapSessionId;
    /** SHA-256 hex of the pinned SSH host key; null until first connection or after reset. */
    private String hostKeySha256;

    // Agent-merged fields (null when no agent registered yet)
    /** Unified list field (agent.hostname). Populate it alongside hostName for compatibility with both frontend versions. */
    @JsonProperty("hostname")
    private String hostname;

    /**
     * Lombok generates only one accessor when {@code hostName} and {@code hostname}
     * differ only in capitalization. Declare the other accessor explicitly so
     * Jackson exposes both JSON fields.
     */
    public String getHostname() {
        return hostname;
    }

    public void setHostname(String hostname) {
        this.hostname = hostname;
    }

    private String os;
    private String arch;
    private String kernel;
    private String cpuModel;
    private Integer cpuCores;
    private Long memTotal;
    private String agentVersion;
    private Integer agentStatus;
    private String lastHeartbeat;
    private Double cpuUsage;
    private Double memUsage;
    private Double diskUsage;
    private String registeredAt;
    private String authMode;
    private Long generation;
    private Boolean lifecyclePending;
    private String lifecycleState;
    private com.easyshell.server.model.dto.AgentRuntimeReport runtime;
}
