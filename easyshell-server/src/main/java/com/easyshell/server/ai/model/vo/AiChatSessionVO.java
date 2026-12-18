package com.easyshell.server.ai.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiChatSessionVO {
    public enum OpsSession { CONFIGURATION, INCIDENT }

    private String id;
    private Long workspaceClusterId;
    private String parentSessionId;
    private String agentName;
    private String resourceAgentId;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    private String archivedAt;
    private String title;
    private boolean titlePending;
    private String provider;
    private Integer messageCount;
    private String createdAt;
    private String updatedAt;
    /** True when this transcript belongs to a host-security investigation. */
    private Boolean securityInvestigation;
    private Boolean findingGeneration;
    private OpsSession opsSession;
    /** A separate incident review stays read-only when reopened from the catalog. */
    private boolean reviewOnly;
}
