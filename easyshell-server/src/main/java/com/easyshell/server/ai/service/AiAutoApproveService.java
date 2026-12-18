package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.DispatchConfirmationCreatedEvent;
import com.easyshell.server.service.DispatchConfirmationService;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Set;

/** Events and recovery only nominate candidates. The dispatch transaction decides under lock. */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiAutoApproveService {
    private final ScopedApprovalPolicies policies;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<DispatchConfirmationService> confirmations;

    public record Policy(String mode, List<String> levels, long version, String updatedAt) {}
    public record PolicyRequest(String mode, List<String> levels, @JsonInclude(JsonInclude.Include.NON_NULL) Long version) {}

    static void validate(PolicyRequest request, boolean initial) {
        if (request == null || request.mode() == null || !Set.of("OFF", "FRONTEND", "BACKEND").contains(request.mode())) {
            throw new BusinessException(400, "AUTO_APPROVE_MODE_INVALID");
        }
        if (request.levels() == null || request.levels().stream()
                .anyMatch(level -> level == null || !Set.of("LOW", "MEDIUM", "HIGH").contains(level))) {
            throw new BusinessException(400, "AUTO_APPROVE_LEVELS_INVALID");
        }
        if (!"OFF".equals(request.mode()) && request.levels().isEmpty()) {
            throw new BusinessException(400, "AUTO_APPROVE_LEVELS_REQUIRED");
        }
        if (initial ? request.version() != null && request.version() != 0
                : request.version() == null || request.version() < 0) {
            throw new BusinessException(400, "AUTO_APPROVE_VERSION_INVALID");
        }
    }

    @Transactional(readOnly = true)
    public Policy get(long actor, String sessionId) {
        return policies.get(actor, sessionId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Policy save(long actor, String sessionId, PolicyRequest request, String sourceIp) {
        validate(request, false);
        return policies.write(actor, sessionId, request, sourceIp, false);
    }

    /** Joins the accepted submission or manual scan insert. Replays never reset later edits. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void initialize(long actor, String sessionId, PolicyRequest request) {
        if (request == null) request = new PolicyRequest("OFF", List.of(), null);
        validate(request, true);
        policies.write(actor, sessionId, request, null, true);
    }

    public void confirm(long actor, String sessionId, String taskId, Long version) {
        if (sessionId == null || sessionId.isBlank() || sessionId.length() > 64
                || taskId == null || taskId.isBlank() || taskId.length() > 64
                || version == null || version <= 0) {
            throw new BusinessException(400, "AUTO_APPROVE_CONFIRMATION_INVALID");
        }
        confirmations.getObject().confirmFromPage(taskId, actor, sessionId, version);
    }

    private record Candidate(String task, long actor, String session, long version, String risk) {}
    private static final String BACKEND = """
            SELECT c.pending_task_id,c.submitted_by,w.session_id,p.version,c.risk_level
            FROM dispatch_confirmation c
            JOIN ai_chat_continuation w ON w.wait_ref=c.pending_task_id AND w.user_id=c.submitted_by
            JOIN ai_session_approval p ON p.session_id=w.session_id AND p.actor_id=w.user_id
            WHERE c.source='ai_auto' AND c.status='pending' AND c.consumed_at IS NULL
              AND w.wait_kind='RISK_CONFIRMATION' AND w.state='WAITING'
              AND c.expires_at>CURRENT_TIMESTAMP(6) AND w.expires_at>CURRENT_TIMESTAMP(6)
              AND p.approval_mode='BACKEND'
              AND ((c.risk_level='LOW' AND p.allow_low=TRUE) OR (c.risk_level='MEDIUM' AND p.allow_medium=TRUE)
                   OR (c.risk_level='HIGH' AND p.allow_high=TRUE))
            """;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onConfirmationCreated(DispatchConfirmationCreatedEvent event) {
        if (event == null || !"ai_auto".equals(event.source()) || event.userId() == null
                || event.pendingTaskId() == null || event.riskLevel() == null) return;
        for (var item : candidates(" AND c.pending_task_id=? AND c.submitted_by=?", event.pendingTaskId(), event.userId())) {
            if (event.pendingTaskId().equals(item.task()) && event.riskLevel().equals(item.risk())) approve(item);
        }
    }

    @EventListener
    public void onContinuationWaiting(ChatContinuationWaitingEvent event) {
        if (event == null || !"RISK_CONFIRMATION".equals(event.waitKind()) || event.userId() == null
                || event.sessionId() == null || event.waitRef() == null) return;
        for (var item : candidates(" AND c.pending_task_id=? AND c.submitted_by=?", event.waitRef(), event.userId())) {
            if (event.waitRef().equals(item.task()) && event.sessionId().equals(item.session())) approve(item);
        }
    }

    // Rotate through the bounded recovery set so invalid old waits cannot starve newer ones.
    private static final int BATCH = 20;
    private String cursor = "";

    @Scheduled(fixedDelayString = "${ai.auto-approve.interval-ms:60000}")
    public void approvePending() {
        var batch = candidates(" AND c.pending_task_id>? ORDER BY c.pending_task_id LIMIT " + BATCH, cursor);
        cursor = batch.size() < BATCH ? "" : batch.get(batch.size() - 1).task();
        batch.forEach(this::approve);
    }

    private List<Candidate> candidates(String filter, Object... parameters) {
        try {
            return jdbc.query(BACKEND + filter, (rs, n) -> new Candidate(rs.getString(1), rs.getLong(2),
                    rs.getString(3), rs.getLong(4), rs.getString(5)), parameters);
        } catch (RuntimeException unavailable) {
            log.warn("AI_AUTO_APPROVE_QUERY_FAILED exception={}", unavailable.getClass().getSimpleName());
            return List.of();
        }
    }

    private void approve(Candidate item) {
        try {
            confirmations.getObject().confirmAutomatically(item.task(), item.actor(), item.session(), item.version());
        } catch (BusinessException rejected) {
            if (rejected.getCode() != 409) log.warn("AI_AUTO_APPROVE_REJECTED task={} code={}", item.task(), rejected.getCode());
        } catch (RuntimeException failure) {
            log.warn("AI_AUTO_APPROVE_FAILED task={} exception={}", item.task(), failure.getClass().getSimpleName());
        }
    }
}
