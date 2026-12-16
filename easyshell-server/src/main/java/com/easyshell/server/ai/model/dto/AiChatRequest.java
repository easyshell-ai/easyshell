package com.easyshell.server.ai.model.dto;

import lombok.Data;

import java.util.List;

@Data
public class AiChatRequest {
    /** Capability mode is independent of agentKey and plan confirmation. */
    private com.easyshell.server.ai.context.ChatExecutionMode executionMode = com.easyshell.server.ai.context.ChatExecutionMode.BUILD;
    private String sessionId;
    /** Optional references select data, never an execution scope. Omit nulls from legacy submission digests. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String incidentRef;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String viewerZone;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String connectorId;
    /** Only a fresh, directly submitted chat may initialize a policy. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private com.easyshell.server.ai.service.AiAutoApproveService.PolicyRequest autoApprove;
    /** Real cluster id for a new workspace session; null means global. */
    private Long workspaceClusterId;
    private String resourceAgentId;
    private String agentKey;
    /** Opaque ids returned by the authenticated attachment upload endpoint. */
    private List<String> attachmentIds;
    private String message;
    private String provider;
    private String model;
    /** Optional reasoning/thinking effort override: low, medium, high (null/blank = provider default). */
    private String reasoningEffort;
    private Boolean enableTools;
    private List<String> targetAgentIds;
    private Boolean skipPlanning;
    private Boolean planConfirmed;
    /** Set by authenticated interactive Chat entry points; never part of the request body. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean interactiveChat;

    /** Queue dispatch restores human site access without opting into direct-entry callbacks. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean queuedChat;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isSiteSubmission() { return interactiveChat || queuedChat; }
}
