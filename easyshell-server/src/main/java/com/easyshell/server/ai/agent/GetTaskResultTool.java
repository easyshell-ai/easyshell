package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
public class GetTaskResultTool {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AiDelegatedSessionService delegatedSessions;
    private final AiToolContext context;

    @Autowired
    public GetTaskResultTool(AiDelegatedSessionService delegatedSessions) {
        this(delegatedSessions, null);
    }

    private GetTaskResultTool(AiDelegatedSessionService delegatedSessions, AiToolContext context) {
        this.delegatedSessions = Objects.requireNonNull(delegatedSessions);
        this.context = context;
    }

    public GetTaskResultTool forContext(AiToolContext context) {
        return new GetTaskResultTool(delegatedSessions, Objects.requireNonNull(context));
    }

    @Tool(description = "Look up a direct child's stored status and result by the runId returned by delegateTask. "
            + "Completion is reported automatically. Do not poll or redispatch unknown or interrupted work.")
    public String getTaskResult(@ToolParam(description = "The runId returned by delegateTask") String runId) {
        if (context == null) return "{\"status\":\"PARENT_REQUIRED\"}";
        if (runId == null || runId.isBlank()) return "{\"status\":\"RUN_ID_REQUIRED\"}";
        try {
            return JSON.writeValueAsString(delegatedSessions.result(context, runId));
        } catch (Exception error) {
            // Do not disclose another parent's result, identifiers or provider diagnostics.
            return "{\"status\":\"RESULT_UNAVAILABLE\"}";
        }
    }
}
