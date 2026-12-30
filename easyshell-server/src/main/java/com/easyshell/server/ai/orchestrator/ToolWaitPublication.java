package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.AiChatQuestionService;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;

/** Publish a validated batch before notifying any listener or emitting its wait event. */
@Slf4j
record ToolWaitPublication(AiChatContinuationService continuations, AiChatQuestionService questionService) {

    void publish(OrchestratorRequest request, ToolDispatchLoop.Suspension suspension, ContinuationPayload payload) {
        var runId = request.getRun().runId();
        var context = request.getToolContext();
        String loopKind = request.getSubAgent() == null ? "MAIN" : "SUBAGENT";
        var deadline = questionDeadline(request, suspension, runId);
        var call = suspension.pendingCall();
        boolean ask = "QUESTION".equals(suspension.waitKind())
                && ("askUser".equals(call.name()) || SkillScriptTools.NAME.equals(call.name()));
        String id;
        try {
            id = continuations.createWaitingWithFingerprint(request.getSessionId(), request.getUserId(),
                    runId, loopKind, suspension.waitKind(), suspension.waitRef(), call.id(), call.name(),
                    payload, request.continuationFingerprintParts(), deadline);
        } catch (RuntimeException failure) {
            if (!ask || questionService == null) throw failure;
            id = questionService.committedAsk(context, runId, loopKind, suspension.waitKind(),
                    suspension.waitRef(), call.id(), call.name());
            if (id == null) throw failure;
        }
        if (id == null || id.isBlank()) throw new IllegalStateException("Missing tool continuation");
        if (ask) notifySuspendedAsk(id);
        if (questionService != null && call.name().startsWith("mcpLookup_")) {
            try {
                questionService.notifyMcpApproval(context, suspension.waitRef());
            } catch (RuntimeException unavailable) {
                log.warn("MCP approval notification unavailable for session {}", request.getSessionId());
            }
        }
    }

    private LocalDateTime questionDeadline(OrchestratorRequest request, ToolDispatchLoop.Suspension suspension,
                                           String runId) {
        // Confirmation deadlines instead come from the locked decision during publication.
        if (!"QUESTION".equals(suspension.waitKind())) return null;
        var question = questionService.pendingQuestion(request.getToolContext(), suspension.waitRef());
        if (question == null || !runId.equals(question.runId())
                || !request.getSessionId().equals(question.sessionId())
                || !suspension.waitRef().equals(question.questionId()) || question.expiresAt() == null) {
            throw new IllegalStateException("Question does not belong to the admitted run");
        }
        return question.expiresAt();
    }

    private void notifySuspendedAsk(String continuationId) {
        if (questionService == null || continuationId == null) return;
        try {
            questionService.notifySuspendedAsk(continuationId);
        } catch (RuntimeException unavailable) {
            log.warn("Question notification unavailable for continuation {}", continuationId);
        }
    }
}
