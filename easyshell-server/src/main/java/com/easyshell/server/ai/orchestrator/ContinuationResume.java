package com.easyshell.server.ai.orchestrator;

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
        int totalToolCalls,
        List<ContinuationPayload.ToolCallPayload> turnToolCalls,
        Map<String, String> completedResponses,
        ContinuationPayload.TurnState turnState,
        List<Message> messages,
        ContinuationPayload.SubAgentSpec subAgent,
        String pendingInvocationId) {
    public boolean primaryQuestion() {
        return subAgent == null && "QUESTION".equals(waitKind) && "askUser".equals(pendingToolName)
                && pendingAnswer != null && turnState != null && turnState.siteInteractive() && !turnState.relayChat();
    }
}
