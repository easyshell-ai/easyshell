package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.adaptive.TaskType;
import org.springframework.ai.chat.messages.Message;

import java.util.List;
import java.util.Map;

/** Server-only state needed to continue a suspended main loop. Never read from HTTP. */
public record ContinuationResume(
        String continuationId,
        String waitKind,
        String pendingToolCallId,
        String pendingToolName,
        String pendingAnswer,
        int iteration,
        int consecutiveErrors,
        int totalToolCalls,
        String fullResponseText,
        List<ContinuationPayload.ToolCallPayload> turnToolCalls,
        Map<String, String> completedResponses,
        TaskType taskType,
        ContinuationPayload.GuardPayload repeatedGuard,
        List<Message> messages,
        ExecutionPlan plan,
        ContinuationPayload.SubAgentSpec subAgent,
        int delegationStep) { }
