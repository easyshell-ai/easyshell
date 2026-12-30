package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatSteerService.SteerItem;
import com.easyshell.server.ai.service.ChatSteerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import reactor.core.publisher.FluxSink;

import java.util.*;

/** Holds claimed inputs until a model return proves delivery, including the last-chance drain. */
@Slf4j
@RequiredArgsConstructor
final class TurnSteers {
    private final ChatSteerService chatSteers;
    private final SensitiveDataFilter sensitiveDataFilter;
    private final List<SteerItem> pending = new ArrayList<>();

    boolean claim(OrchestratorRequest request, int iteration, List<Message> messages,
                  FluxSink<AgentEvent> sink, boolean closing) {
        String sessionId = request.getSessionId();
        if (chatSteers == null || sessionId == null) return false;
        ChatSteerService.ClaimResult claimed;
        try {
            claimed = closing ? chatSteers.closeAndClaim(sessionId, request.getRun()::snapshotSegment)
                    : chatSteers.claimPending(sessionId, request.getRun()::snapshotSegment);
        } catch (RuntimeException unavailable) {
            log.warn("Steer claim skipped for session {} closing={}: {}", sessionId, closing,
                    unavailable.getClass().getSimpleName());
            return false;
        }
        if (claimed == null || claimed.isEmpty()) return false;
        var sealed = claimed.sealedAssistant();
        if (sealed != null) {
            request.getRun().resetSegmentAfterSeal(sealed.messageId());
        }
        List<AgentEvent.AdmittedSteer> admitted = claimed.steers().stream()
                .map(item -> new AgentEvent.AdmittedSteer(item.messageId(), item.displayText(), item.createdAt(), item.role()))
                .toList();
        sink.next(AgentEvent.steerAdmitted(
                iteration,
                sealed == null ? null : sealed.messageId(),
                sealed == null ? null : sealed.content(),
                sealed == null ? null : sealed.createdAt(),
                sealed == null ? null : sealed.segments(),
                admitted));
        appendSteerItems(request.getSessionId(), messages, claimed.steers());
        pending.addAll(claimed.steers());
        return true;
    }

    boolean admit(OrchestrationRun run, TurnToolContext tools) {
        if (pending.isEmpty()) return false;
        if (pending.stream().anyMatch(SteerItem::report)) tools.withdrawForms();
        tools.withdrawSkillScript();
        boolean human = false;
        for (var item : pending) {
            if (item.report()) continue;
            run.admitSteer(item.messageId());
            human = true;
        }
        return human;
    }

    /** Delete after model confirmation, then publish the replayable timeline event. */
    void confirm(FluxSink<AgentEvent> sink) {
        if (pending.isEmpty()) return;
        var delivered = List.copyOf(pending);
        pending.clear();
        List<SteerItem> applied;
        try {
            applied = chatSteers.confirmDelivered(delivered);
        } catch (RuntimeException unavailable) {
            // History is already written; run-end cleanup marks SENDING FAILED and never
            // resends. Do not fail the model turn just because the acknowledgement write failed.
            log.warn("Steer Phase B skipped: {}", unavailable.getClass().getSimpleName());
            return;
        }
        if (applied == null) return;
        for (SteerItem item : applied) {
            sink.next(AgentEvent.steerApplied(item.messageId(), item.displayText(), item.role()));
        }
    }

    /** Only the queue's durable report binding distinguishes context from a human steer. */
    private void appendSteerItems(String sessionId, List<Message> messages, List<SteerItem> items) {
        for (var item : items) {
            String text = sensitiveDataFilter.filter(item.text());
            messages.add(item.report() ? ContinuationPayload.report(sessionId, item.messageId(), text)
                    : UserMessage.builder().text(text).metadata(Map.of(ContinuationPayload.USER_MESSAGE_ID, item.messageId())).build());
        }
    }

    /** Run-end safety net; independent of which model loop path ended the turn. */
    static void finish(ChatSteerService chatSteers, OrchestratorRequest request) {
        if (chatSteers == null || request.getSessionId() == null) return;
        var run = request.getRun();
        String status;
        boolean stoppedByUser = false;
        if (run != null && run.isWaitingInput()) status = "WAITING_INPUT";
        else if (run != null && run.isFailed()) status = "FAILED";
        else if (run != null && run.isCancelled()) {
            stoppedByUser = run.isStoppedByUser();
            status = stoppedByUser ? "CANCELLED" : "INTERRUPTED";
        } else status = "COMPLETED";
        try {
            chatSteers.completeRun(request.getSessionId(), status, stoppedByUser);
        } catch (RuntimeException failure) {
            log.warn("Steer run-end cleanup failed for session {}: {}",
                    request.getSessionId(), failure.getClass().getSimpleName());
        }
    }
}
