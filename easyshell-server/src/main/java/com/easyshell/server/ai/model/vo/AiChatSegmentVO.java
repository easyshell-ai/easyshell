package com.easyshell.server.ai.model.vo;

import com.easyshell.server.ai.assistant.GuardedAnswer;
import com.easyshell.server.ai.service.ChatMessageServerSegments;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Ordered presentation of one completed assistant turn. Server-owned from run events. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AiChatSegmentVO {
    /** text, tool or facts. */
    private String kind;
    private String text;
    private GuardedAnswer.Facts facts;

    public boolean requiresStorage() {
        return "tool".equals(kind) || "facts".equals(kind) && facts != null;
    }

    private String toolCallId;
    private String toolName;
    private String toolArgs;
    private String toolResult;
    /** Durable risk-confirmation task id when this tool call suspended for human confirmation. */
    private String approvalTaskId;
    /** Durable question id for a tool call that waited for the user. */
    private String questionId;
    /** RUNNING, WAITING_APPROVAL, COMPLETED, FAILED or CANCELLED; server-owned. */
    private String partStatus;

    public String getToolArgs() {
        return ChatMessageServerSegments.displayArgs(toolName, toolArgs);
    }

    public String getToolResult() {
        return ChatMessageServerSegments.displayResult(toolName, toolResult);
    }

    public String getText() {
        return ChatMessageServerSegments.privatePayload(toolName, text) ? null : text;
    }
}
