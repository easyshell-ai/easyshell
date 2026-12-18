package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

@Slf4j
@Component
public class DelegateTaskTool {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AgentExecutionResolver resolver;
    private final AiDelegatedSessionService delegatedSessions;
    private final AiToolContext context;

    @Autowired
    public DelegateTaskTool(AgentExecutionResolver resolver, AiDelegatedSessionService delegatedSessions) {
        this(resolver, delegatedSessions, null);
    }

    private DelegateTaskTool(AgentExecutionResolver resolver, AiDelegatedSessionService delegatedSessions,
                             AiToolContext context) {
        this.resolver = Objects.requireNonNull(resolver);
        this.delegatedSessions = Objects.requireNonNull(delegatedSessions);
        this.context = context;
    }

    public DelegateTaskTool forContext(AiToolContext context) {
        return new DelegateTaskTool(resolver, delegatedSessions, Objects.requireNonNull(context));
    }

    public String delegateTask(String agentType, String description, String prompt) {
        return delegateTask(agentType, description, prompt, null, null, null);
    }

    @Tool(description = "Delegate a background task to expert, operations or security within the current resource "
            + "and execution limits. Include the necessary context in the prompt; the child does not receive "
            + "your conversation or tool bindings. New children start with core tools plus your explicit selection. "
            + "Reuse a direct child's ID for a follow-up with its own history and tools. "
            + "Returns childSessionId, runId and status on admission. Do not poll.")
    public String delegateTask(
            @ToolParam(description = "Agent slot ID: expert, operations or security") String agentType,
            @ToolParam(description = "Short task description") String description,
            @ToolParam(description = "Self-contained task, context, constraints and requested evidence") String prompt,
            @ToolParam(required = false, description = "Exact idle child session ID for a follow-up") String childSessionId,
            @ToolParam(required = false, description = "Additional tool IDs for a new child only") List<String> toolIds,
            @ToolParam(required = false, description = "Additional group IDs for a new child only") List<String> groupIds) {
        if (context == null) return "{\"status\":\"PARENT_REQUIRED\",\"executed\":false}";
        if (prompt == null || prompt.isBlank()) return "{\"status\":\"PROMPT_REQUIRED\",\"executed\":false}";
        AgentDefinition agent;
        try {
            agent = resolver.delegation(agentType);
        } catch (RuntimeException failure) {
            log.warn("Failed to resolve delegation slot: sessionId={}, failureType={}",
                    context.sessionId(), failure.getClass().getSimpleName());
            return "{\"status\":\"UNAVAILABLE\",\"executed\":false,\"retryable\":true}";
        }
        if (agent == null) {
            return JSON.createObjectNode().put("status", "REJECTED").put("executed", false)
                    .put("reason", "INVALID_AGENT_SLOT").set("slots", JSON.valueToTree(AgentDefinitionCatalog.KEYS))
                    .toString();
        }
        try {
            var delegated = childSessionId == null && toolIds == null && groupIds == null
                    ? delegatedSessions.delegate(context, agent, description, prompt)
                    : delegatedSessions.delegate(context, agent, description, prompt, childSessionId,
                            toolIds == null ? List.of() : toolIds, groupIds == null ? List.of() : groupIds);
            return JSON.createObjectNode()
                    .put("childSessionId", delegated.childSessionId())
                    .put("runId", delegated.runId())
                    .put("status", delegated.status())
                    .put("message", "Terminal reports arrive as <background-result kind=\"subagent\">. "
                            + "Do not poll. Continue independent work or end this turn.")
                    .toString();
        } catch (AiDelegatedSessionService.Rejected rejected) {
            return "{\"status\":\"REJECTED\",\"executed\":false,\"reason\":\"CHILD_OR_SELECTION_UNAVAILABLE\"}";
        } catch (RuntimeException e) {
            log.error("DelegateTask failed: sessionId={}, type={}, failureType={}",
                    context.sessionId(), agentType, e.getClass().getSimpleName());
            return "{\"status\":\"OUTCOME_UNKNOWN\",\"retryable\":false,"
                    + "\"message\":\"Verify the child session status. Do not repeat the submission.\"}";
        }
    }
}
