package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.evidence.IncidentReviews;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.ContinuationResume;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.service.AiChatContinuationService.Fingerprint;
import com.easyshell.server.ai.service.AiChatContinuationService.Row;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/** Rebuild a suspended turn from its claim and persisted inputs before allocating a successor. */
@Slf4j
record ContinuationRecovery(Row row, ContinuationPayload payload, ChatSessionLinks links) {

    private boolean delegated() {
        return "SUBAGENT".equals(row.loopKind());
    }

    AiToolContext requireContext(AiChatSession session, JdbcTemplate jdbc) {
        boolean delegated = delegated();
        if (delegated != (payload.subAgent() != null) || delegated != (session.getParentSessionId() != null)
                || delegated && !row.userId().equals(session.getUserId())) {
            throw new BusinessException(409, "Continuation session ownership changed");
        }
        if (delegated && !ChatSessionLinks.NONE.equals(links)) {
            throw new BusinessException(409, "SESSION_BINDING_CONFLICT");
        }
        AiToolContext context = payload.toolContext(row.sessionId(), row.userId()).withLinks(links);
        if (links.generation() != null) {
            var saved = payload.turnState();
            if (saved == null || !links.equals(saved.links()) || !"MAIN".equals(row.loopKind())
                    || !(context.scope() instanceof AiToolContext.Global) || context.executionMode() != ChatExecutionMode.BUILD
                    || !payload.enableTools() || !row.userId().equals(session.getUserId())) {
                throw new ChatAdmissionRejection(409, "SESSION_BINDING_CONFLICT");
            }
            links.requireGenerationTurn(jdbc, row.sessionId(), row.userId(), row.suspendedRunId(), false);
        }
        return context;
    }

    Fingerprint reauthorize(AiToolContext context, OrchestratorEngine engine, AiChatContinuationService continuations) {
        var child = payload.subAgent();
        List<String> toolNames;
        String agentHash;
        if (child != null) {
            toolNames = engine.subAgentToolNames(context, child.permissions(), child.name());
            agentHash = child.hash();
        } else {
            toolNames = payload.selectedMcpId() == null && payload.selectedKnowledgeBaseId() == null
                    ? engine.filteredToolNames(context, payload.enableTools(), payload.agentKey())
                    : engine.filteredToolNames(context, payload.enableTools(), payload.agentKey(),
                            payload.selectedMcpId(), payload.selectedKnowledgeBaseId());
            agentHash = engine.agentHash(payload.agentKey());
        }
        var fingerprint = continuations.fingerprintParts(context, payload.agentKey(),
                agentHash, toolNames, payload.provider(), payload.model());
        requireAuthorization(fingerprint);
        return fingerprint;
    }

    private void requireAuthorization(Fingerprint fingerprint) {
        boolean authorizationMatches = row.authorizationDigest() != null
                ? fingerprint.authorizationDigest().equals(row.authorizationDigest())
                : fingerprint.combined().equals(row.contextFingerprint());
        boolean runtimeDrift = row.runtimeDigest() != null
                && !fingerprint.runtimeDigest().equals(row.runtimeDigest());
        if (!authorizationMatches) {
            // Legacy rows have no split digest. A risk confirmation is already an approved
            // platform action, so retain the old compatibility behavior for that one case.
            if (row.authorizationDigest() == null && "RISK_CONFIRMATION".equals(row.waitKind())) {
                log.warn("CONTINUATION_LEGACY_FINGERPRINT_DRIFT_RESUME session={} continuation={}",
                        row.sessionId(), row.id());
            } else {
                throw new BusinessException(409, "Continuation authorization changed");
            }
        } else if (runtimeDrift) {
            // Tool catalog/agent/model drift is rebound; security scope already matched.
            log.info("CONTINUATION_RUNTIME_DRIFT_REBOUND session={} continuation={}",
                    row.sessionId(), row.id());
        }
    }

    void requireInteraction(AiChatSession session, IncidentReviews incidentReviews) {
        var saved = payload.turnState();
        if (saved == null) return;
        if (saved.relayChat() && (delegated() || !payload.enableTools()
                || !ChatSessionLinks.NONE.equals(links) || saved.siteInteractive() || saved.interactiveChat()
                || saved.interactiveHostInventory() || saved.incidentRef() != null || saved.connectorId() != null)) {
            throw new BusinessException(409, "Invalid relay continuation");
        }
        if (saved.siteInteractive()) {
            if (session.getParentSessionId() != null || payload.subAgent() != null) {
                throw new BusinessException(409, "Invalid interactive continuation");
            }
            if (saved.incidentRef() != null) {
                incidentReviews.revalidate(session, row.userId(), saved.incidentRef(), payload.enableTools());
            }
        }
    }

    private ContinuationResume replay(List<Message> messages) {
        Map<String, String> completed = new LinkedHashMap<>();
        for (ContinuationPayload.ToolResponsePayload response : payload.completedResponses()) {
            completed.put(response.id(), response.replayData());
        }
        return new ContinuationResume(row.id(), row.waitKind(),
                row.pendingToolCallId(), row.pendingToolName(), row.answerJson(),
                payload.loop().iteration(), payload.loop().totalToolCalls(),
                payload.turnToolCalls(), completed, payload.turnState(), messages,
                payload.subAgent(), payload.pendingInvocationId());
    }

    OrchestratorRequest restore(AiToolContext context, Fingerprint fingerprint, List<Message> messages,
                                JdbcTemplate jdbc, ResumeHistory history, AiChatSession session) {
        var request = new OrchestratorRequest();
        request.setOperationsStartup(links.startupTurn(jdbc, row.sessionId(), row.userId(), row.suspendedRunId()));
        request.setInvestigationRetry(history.investigationRetry());
        request.setSessionId(row.sessionId());
        request.setUserId(row.userId());
        request.setSourceIp(payload.sourceIp());
        request.setExecutionMode(ChatExecutionMode.valueOf(payload.executionMode()));
        request.setToolContext(context);
        request.setInteractiveHostInventory(ChatRunPreparation.isSingleHostInventorySession(session, context));
        request.setAgentKey(payload.agentKey());
        request.setProvider(payload.provider());
        request.setModel(payload.model());
        request.setReasoningEffort(payload.loop().reasoningEffort());
        request.setEnableTools(payload.enableTools());
        request.setSelectedMcpId(payload.selectedMcpId());
        request.setSelectedKnowledgeBaseId(payload.selectedKnowledgeBaseId());
        request.setContinuationFingerprint(fingerprint.combined());
        request.setContinuationAuthorizationDigest(fingerprint.authorizationDigest());
        request.setContinuationRuntimeDigest(fingerprint.runtimeDigest());
        request.setResume(replay(messages));
        if (payload.turnState() != null) {
            request.setResumedTasks(payload.loop().taskObservations());
        }
        return request;
    }
}
