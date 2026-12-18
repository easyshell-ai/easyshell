package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.AiChatQueueRepository.DeliverySession;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The single server-side decision point for "may this session take a steer?" and
 * "may this session send its next queue row?".
 *
 * <p>Lock order is part of the contract: every caller holds the {@code ai_chat_session}
 * row lock (via {@link AiChatQueueRepository#lockSession(String)}) before any
 * queue row is read for update or written. {@link #evaluateLocked(String)} is
 * {@code MANDATORY} so a caller without a transaction fails fast instead of silently
 * taking the queue lock first.</p>
 */
@Service
public class SessionDeliveryGate {
    private final AiChatRuns runs;
    private final AiChatQueueRepository queue;
    private final AiLegacySessionWriter writer;
    private final AiSessionAccess access;
    private final Map<String, Long> stoppedAt = new ConcurrentHashMap<>();

    @Value("${easyshell.chat.stop-wait-ms:2000}")
    private long stopWaitMs = 2_000;

    public SessionDeliveryGate(AiChatRuns runs, AiChatQueueRepository queue) {
        this(runs, queue, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SessionDeliveryGate(AiChatRuns runs, AiChatQueueRepository queue,
                               AiLegacySessionWriter writer, AiSessionAccess access) {
        this.runs = runs;
        this.queue = queue;
        this.writer = writer;
        this.access = access;
    }

    public record Decision(DeliverySession session, boolean canSteer, boolean canDispatch,
                           boolean unfinishedRun, boolean waitingAnswer, boolean stopWait) {
        public String reason() {
            if (canSteer) return "当前回答进行中";
            if (waitingAnswer) return "正在等待回答";
            if (stopWait) return "刚停止回答，请稍后再发送";
            if (unfinishedRun) return "当前回答正在收尾";
            return "当前不能立即发送";
        }
    }

    /** Caller must already hold a transaction; this method takes the session row lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Decision evaluateLocked(String sessionId) {
        return evaluate(sessionId);
    }

    /**
     * Gate plus queue claim in one short transaction. Returns null when dispatch is not
     * allowed or there is no eligible queue row. Steer rows can never be claimed here.
     */
    @Transactional
    public AiChatQueueRepository.Claim claimNextQueue(String sessionId, Instant now) {
        Decision decision = evaluate(sessionId);
        if (!decision.canDispatch()) return null;
        var candidates = queue.firstQueueForSessionForUpdate(sessionId, now, 1);
        if (candidates.isEmpty()) return null;
        AiChatQueueRepository.Row row = candidates.get(0);
        var root = decision.session();
        if (!row.sessionId().equals(root.id()) || root.archived() || root.generation()) {
            queue.fail(row.id(), "SESSION_BINDING_CONFLICT");
            return null;
        }
        boolean investigation = queue.investigation(sessionId);
        if (investigation || root.parentId() != null) {
            appendReport(root, row, investigation);
            return null;
        }
        // Only a trusted outbox entry may belong to a different actor in a shared conversation.
        if (row.userId() != root.owner() && !queue.isSubagentReport(row.id())) {
            queue.fail(row.id(), "SESSION_BINDING_CONFLICT");
            return null;
        }
        return queue.claimQueue(row);
    }

    /** A nested parent resumes only on explicit delegation. A new turn on a settled
     * investigation would also supersede the failed attempt's retry evidence. */
    private void appendReport(DeliverySession parent, AiChatQueueRepository.Row row, boolean investigation) {
        SubagentTerminalNotificationService.Notification report;
        try {
            report = queue.report(row).orElseThrow(() -> new BusinessException(409,
                    investigation ? AiChatQueueRepository.INVESTIGATION_PROTECTED : "Child session is read-only"));
            if (investigation && !access.investigationFinished(row.sessionId(), row.userId())) return;
            if (parent.parentId() != null) {
                var child = access.requireReadable(report.childSessionId(), row.userId());
                if (!parent.id().equals(child.getParentSessionId()) || parent.id().equals(child.getId())
                        || !Long.valueOf(row.userId()).equals(child.getUserId())
                        || row.userId() != parent.owner()) {
                    throw new BusinessException(409, "Background report lineage changed");
                }
            }
        } catch (BusinessException rejected) {
            queue.fail(row.id(), rejected.getMessage());
            return;
        }
        var claim = queue.claimQueue(row);
        if (claim == null) return;
        var message = writer.appendBackgroundReport(row.sessionId(), report.resultBody(), SubagentReportReference.from(report).encode());
        queue.recordHistory(report, message);
        if (queue.complete(claim) != 1) throw new IllegalStateException("Report claim lost");
    }

    @EventListener
    @org.springframework.core.annotation.Order(5)
    public void onRunEnded(ChatRunEndedEvent event) {
        if (event.stoppedByUser()) stoppedAt.put(event.sessionId(), System.nanoTime());
    }

    private Decision evaluate(String sessionId) {
        var session = queue.requireSession(sessionId);
        boolean unfinished = queue.hasUnfinishedRun(sessionId);
        boolean waitingAnswer = queue.hasActiveContinuation(sessionId);
        boolean open = runs != null && runs.acceptsSteer(sessionId);
        boolean stopWait = inStopWait(sessionId);
        return new Decision(session, open && !waitingAnswer,
                !unfinished && !waitingAnswer && !stopWait,
                unfinished, waitingAnswer, stopWait);
    }

    private boolean inStopWait(String sessionId) {
        Long started = stoppedAt.get(sessionId);
        if (started == null) return false;
        if (System.nanoTime() - started < stopWaitMs * 1_000_000L) return true;
        stoppedAt.remove(sessionId, started);
        return false;
    }
}
