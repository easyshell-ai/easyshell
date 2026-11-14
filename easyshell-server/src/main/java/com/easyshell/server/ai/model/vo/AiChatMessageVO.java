package com.easyshell.server.ai.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiChatMessageVO {
    private Long id;
    private String sessionId;
    private String role;
    private String content;
    private String toolName;
    private String processData;
    private String createdAt;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private String serverToolResultsJson;

    @com.fasterxml.jackson.annotation.JsonProperty(value = "toolResults", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> getToolResults() {
        return com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult.readServerColumn(serverToolResultsJson);
    }
}
