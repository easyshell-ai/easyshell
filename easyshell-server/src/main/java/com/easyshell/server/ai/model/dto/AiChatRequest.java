package com.easyshell.server.ai.model.dto;

import lombok.Data;

import java.util.List;

@Data
public class AiChatRequest {
    /** Capability mode is independent of agentKey and plan confirmation. */
    private com.easyshell.server.ai.context.ChatExecutionMode executionMode = com.easyshell.server.ai.context.ChatExecutionMode.BUILD;
    private String sessionId;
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
}
