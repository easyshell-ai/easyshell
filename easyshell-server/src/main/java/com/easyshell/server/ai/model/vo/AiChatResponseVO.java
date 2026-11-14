package com.easyshell.server.ai.model.vo;

import com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiChatResponseVO {
    private String sessionId;
    private String content;
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private List<TrustedWorkflowDraftResult> toolResults;
}
