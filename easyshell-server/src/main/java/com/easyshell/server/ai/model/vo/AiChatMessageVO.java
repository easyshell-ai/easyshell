package com.easyshell.server.ai.model.vo;

import com.easyshell.server.ai.service.ChatMessageServerSegments;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import com.fasterxml.jackson.annotation.JsonInclude;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiChatMessageVO {
    private Long id;
    private String sessionId;
    private String role;
    /** Resolved model of a confirmed provider response, independent of the next request's selection. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String actualModel;
    public enum TaskOrigin {
        OPS_CONFIGURE, OPS_MANUAL, OPS_INCIDENT, OPS_FOLLOW_UP, SCAN_MANUAL, SCAN_RETRY, SCAN_TIMER, SCAN_IMMEDIATE,
        FINDING_GENERATION, DELEGATION, UNKNOWN
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private TaskOrigin taskOrigin;
    private String content;
    private String toolName;
    private String processData;
    /** Ordered text/tool presentation for a completed assistant turn. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private java.util.List<AiChatSegmentVO> segments;
    private String createdAt;
    @Builder.Default
    private java.util.List<com.easyshell.server.ai.attachment.AttachmentService.Metadata> attachments = java.util.List.of();

    @com.fasterxml.jackson.annotation.JsonIgnore
    private String serverToolResultsJson;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private String serverTargetRefsJson;

    public String getContent() {
        return ChatMessageServerSegments.displayResult(toolName, content);
    }

    public String getProcessData() {
        return ChatMessageServerSegments.displayProcessData(toolName, processData);
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "refs", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public java.util.List<ChatTargetRef> getRefs() {
        return ChatTargetRef.readServerColumn(serverTargetRefsJson);
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "toolResults", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> getToolResults() {
        return com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult.readServerColumn(serverToolResultsJson);
    }
}
