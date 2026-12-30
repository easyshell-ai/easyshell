package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.service.ChatContinuationWaitingEvent;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.DispatchProvenanceCodec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/** Only the plan owner's active, suspended tool call can consume a plan approval. */
@Component
@RequiredArgsConstructor
@Slf4j
public class AiOpsAutoApproval {
    private final AiOpsStore store;
    private final ObjectProvider<DispatchConfirmationService> confirmations;
    private final DispatchProvenanceCodec provenance = new DispatchProvenanceCodec();

    // MySQL's outer FOR UPDATE does not make nested reads current. Lock the matching business
    // evidence and check for superseding rows in the same transaction as the signed decision.
    private static final String WAITING = """
            SELECT c.pending_task_id,c.submitted_by,c.risk_level,c.source,s.plan_id,s.plan_version,s.session_id,
                p.approval_revision,s.run_id,w.suspended_run_id,s.incident_id,s.trigger_kind,s.requested_by,s.wake_version,
                w.id AS wait_id,v.invocation_id,v.tool_name,LEAST(w.expires_at,c.expires_at) AS deadline,
                c.provenance_json
            FROM ai_chat_continuation w
            JOIN dispatch_confirmation c ON c.pending_task_id=w.wait_ref AND c.submitted_by=w.user_id
            JOIN ai_ops_start s ON s.session_id=w.session_id AND s.actor_id=c.submitted_by
            JOIN ai_ops_plan p ON p.id=s.plan_id AND p.actor_id=s.actor_id AND p.version=s.plan_version
            JOIN ai_chat_shell_invocation v ON v.approval_task_id=c.pending_task_id AND v.session_id=w.session_id
                AND v.actor_user_id=w.user_id AND v.origin_run_id=w.suspended_run_id AND v.tool_name=w.pending_tool_name
            WHERE w.wait_kind='RISK_CONFIRMATION' AND w.state='WAITING'
              AND w.loop_kind='MAIN' AND w.parent_continuation_id IS NULL AND w.parent_link_required=FALSE
              AND w.answer_json IS NULL AND w.successor_run_id IS NULL AND w.resolved_at IS NULL
              AND w.suspended_run_id<>'' AND w.pending_tool_call_id<>'' AND w.expires_at>CURRENT_TIMESTAMP(6)
              AND v.dispatched_task_id IS NULL
              AND c.status='pending' AND c.consumed_at IS NULL AND c.dispatched_task_id IS NULL
              AND c.expires_at>CURRENT_TIMESTAMP(6)
              AND c.risk_level IN ('LOW','MEDIUM','HIGH') AND p.enabled=TRUE AND p.deleted=FALSE
              AND s.status IN ('RUNNING','WAITING','COMPLETED') AND s.run_id<>''
              AND ((s.incident_id IS NULL AND NOT EXISTS (
                    SELECT 1 FROM ai_ops_start newer WHERE newer.plan_id=s.plan_id
                      AND newer.incident_id IS NULL AND newer.start_order>s.start_order %1$s))
                OR EXISTS (SELECT 1 FROM ai_ops_incident i WHERE i.id=s.incident_id AND i.plan_id=s.plan_id
                      AND i.subscription_id IS NULL AND p.wake_enabled=TRUE AND COALESCE(i.wake_version,1)=p.wake_version
                      AND i.session_id=s.session_id AND i.actor_id=s.actor_id AND i.status='FIRING' %1$s))
              AND ((c.source='ai_ops_collector' AND v.tool_name IN ('createOpsRule','updateOpsRule') AND EXISTS (
                    SELECT 1 FROM ai_ops_collector_consent g WHERE g.pending_task_id=c.pending_task_id
                      AND g.plan_id=s.plan_id AND g.plan_version=s.plan_version AND g.completed=FALSE %1$s))
                OR (c.source='ai_auto' AND v.tool_name='executeScript' AND c.signature_version=2
                      AND s.incident_id IS NOT NULL AND c.provenance_json IS NOT NULL)
                OR (c.source='ai_ops' AND v.tool_name='proposeOpsRepair' AND EXISTS (
                    SELECT 1 FROM ai_ops_repair_attempt a WHERE a.pending_task_id=c.pending_task_id
                      AND a.plan_id=s.plan_id AND a.session_id=s.session_id AND a.actor_id=s.actor_id
                      AND a.incident_id=s.incident_id AND a.invocation_id=v.invocation_id
                      AND a.state='PENDING' AND a.dispatched_task_id IS NULL %1$s)))
            """;

    private record Pending(String task, long actor, String risk, String source, long planId, long version, long revision,
                           String session, String initialRun, String suspendedRun, Long incidentId, LocalDateTime deadline,
                           OpsStartOrigin origin, String waitId, String invocation, String tool,
                           String provenance) {}

    private static final RowMapper<Pending> PENDING = (rs, n) -> new Pending(rs.getString("pending_task_id"),
            rs.getLong("submitted_by"), rs.getString("risk_level"), rs.getString("source"), rs.getLong("plan_id"),
            rs.getLong("plan_version"), rs.getLong("approval_revision"), rs.getString("session_id"), rs.getString("run_id"),
            rs.getString("suspended_run_id"), rs.getObject("incident_id", Long.class), AiOpsStore.time(rs, "deadline"),
            OpsStartOrigin.read(rs, "wake_version"), rs.getString("wait_id"), rs.getString("invocation_id"),
            rs.getString("tool_name"), rs.getString("provenance_json"));

    /** Called with the signed confirmation locked. Take the plan lock before its starts and incidents. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean allows(DispatchConfirmation confirmation, DispatchSource source) {
        if (source == null || source.type() != DispatchSource.Type.CHAT_SESSION) return false;
        var plan = store.start(source.id()).flatMap(start -> store.findPlan(start.planId(), true)).orElse(null);
        if (plan == null) return false;
        var item = store.optional(WAITING.formatted("FOR UPDATE") + """
                 AND c.pending_task_id=? AND c.submitted_by=? AND w.session_id=? FOR UPDATE
                """, PENDING,
                confirmation.getPendingTaskId(), confirmation.getSubmittedBy(), source.id()).orElse(null);
        return item != null && item.session().equals(source.id()) && item.task().equals(confirmation.getPendingTaskId())
                && item.source().equals(confirmation.getSource()) && item.risk().equals(confirmation.getRiskLevel())
                && (!"ai_auto".equals(item.source()) || item.provenance().equals(confirmation.getProvenanceJson()))
                && eligible(item, plan, true);
    }

    private boolean eligible(Pending item, AiOpsStore.PlanRow plan, boolean lock) {
        if (plan.id() != item.planId() || !plan.enabled() || plan.version() != item.version()
                || plan.approvalRevision() != item.revision() || plan.actorId() != item.actor()
                || !plan.definition().approvalLevels().contains(item.risk())) return false;
        if (item.incidentId() == null && !item.origin().configurationAllowed(plan)) return false;
        if ("ai_auto".equals(item.source()) && (!plan.definition().scriptLevels().contains(item.risk())
                || !incidentScript(item))) return false;
        return exactWait(item, lock);
    }

    private boolean incidentScript(Pending item) {
        if (item.incidentId() == null) return false;
        try {
            var frozen = provenance.decode(item.provenance());
            var expected = new DispatchProvenance.Incident(item.planId(), item.version(), item.incidentId(), item.initialRun());
            if (!expected.equals(frozen.incident()) || frozen.actorUserId() != item.actor()
                    || !item.session().equals(frozen.sessionId())) return false;
            var proof = frozen.hostProofs().get(0);
            return store.optional("SELECT agent_id,generation FROM ai_ops_incident WHERE id=?",
                    (rs, n) -> proof.resourceId().equals(rs.getString("agent_id"))
                            && rs.getLong("generation") == proof.resourceGeneration(), item.incidentId()).orElse(false);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private boolean exactWait(Pending item, boolean lock) {
        if (item.incidentId() != null && !item.origin().validFor(item.actor(), item.incidentId())) return false;

        // A start owns the session's first run forever. A later owner turn needs a completed
        // startup, including its final attempt if it resumed. Each turn has its own attempt one.
        // The waiting event can arrive before the current attempt projects WAITING_APPROVAL.
        var runs = store.jdbc.query("""
                SELECT a.run_id,w.session_id,w.suspended_run_id,w.wait_ref,w.pending_tool_name,
                       w.pending_tool_call_id,w.payload_json FROM ai_ops_start op
                JOIN ai_chat_run_snapshot admitted ON admitted.run_id=op.run_id AND admitted.session_id=op.session_id
                JOIN ai_chat_session s ON s.id=op.session_id AND s.user_id=op.actor_id
                JOIN ai_chat_turn t ON t.session_id=s.id AND t.user_id=s.user_id
                JOIN ai_chat_run_attempt first_run ON first_run.turn_id=t.id AND first_run.session_id=t.session_id
                    AND first_run.attempt_no=1
                JOIN ai_chat_run_snapshot first_snapshot ON first_snapshot.run_id=first_run.run_id
                    AND first_snapshot.session_id=t.session_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=t.session_id AND a.run_id=t.active_run_id
                JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id AND r.session_id=a.session_id
                JOIN ai_chat_continuation w ON w.id=? AND w.suspended_run_id=a.run_id AND w.state='WAITING'
                    AND w.session_id=t.session_id AND w.user_id=t.user_id AND w.payload_version=?
                WHERE op.run_id=? AND t.session_id=? AND t.user_id=? AND a.run_id=?
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot earlier WHERE earlier.session_id=op.session_id
                                  AND earlier.run_order<admitted.run_order %1$s)
                  AND ((op.status IN ('RUNNING','WAITING') AND first_run.run_id=op.run_id)
                    OR (op.status='COMPLETED' AND EXISTS (
                        SELECT 1 FROM ai_chat_run_attempt origin
                        JOIN ai_chat_turn startup ON startup.id=origin.turn_id AND startup.session_id=origin.session_id
                        JOIN ai_chat_run_attempt done ON done.turn_id=startup.id AND done.session_id=startup.session_id
                        JOIN ai_chat_run_snapshot terminal ON terminal.run_id=done.run_id AND terminal.session_id=done.session_id
                        WHERE origin.run_id=op.run_id AND origin.session_id=op.session_id AND origin.attempt_no=1
                          AND startup.user_id=t.user_id AND startup.id<>t.id AND startup.status='COMPLETED'
                          AND startup.finished_at<=t.created_at AND startup.active_run_id IS NULL
                          AND startup.approval_task_id IS NULL AND startup.question_id IS NULL
                          AND done.status='COMPLETED' AND done.finished_at<=t.created_at
                          AND terminal.status='COMPLETED' AND terminal.finished=TRUE
                          AND terminal.run_order<first_snapshot.run_order
                          AND (done.attempt_no=1 OR (done.attempt_no>1 AND origin.status='SUSPENDED'
                               AND origin.finished_at IS NULL AND admitted.status='WAITING_INPUT' AND admitted.finished=TRUE))
                          AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt newer WHERE newer.turn_id=startup.id
                                          AND newer.attempt_no>done.attempt_no %1$s)
                        %1$s)))
                  AND (a.attempt_no=1 OR (a.attempt_no>1 AND first_run.status='SUSPENDED' AND first_run.finished_at IS NULL
                       AND first_snapshot.status='WAITING_INPUT' AND first_snapshot.finished=TRUE
                       AND first_snapshot.run_order<r.run_order))
                  AND s.archived_at IS NULL AND s.parent_session_id IS NULL AND s.review_incident_ref IS NULL
                  AND t.finished_at IS NULL AND a.finished_at IS NULL AND t.question_id IS NULL
                  AND ((t.status='RUNNING' AND a.status='RUNNING' AND t.approval_task_id IS NULL
                        AND ((r.status='RUNNING' AND r.finished=FALSE) OR (r.status='WAITING_INPUT' AND r.finished=TRUE)))
                    OR (t.status='WAITING_APPROVAL' AND t.approval_task_id=?
                        AND a.status='SUSPENDED' AND r.status='WAITING_INPUT' AND r.finished=TRUE))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt b WHERE b.turn_id=t.id AND b.attempt_no>a.attempt_no %1$s)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_turn u WHERE u.session_id=t.session_id AND u.id<>t.id
                                  AND (u.finished_at IS NULL OR u.created_at>t.created_at
                                       OR (u.created_at=t.created_at AND u.id>t.id)) %1$s)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation other_wait WHERE other_wait.session_id=t.session_id
                                  AND other_wait.id<>w.id AND other_wait.state IN ('WAITING','READY','RESUMING') %1$s)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=t.session_id
                                  AND x.run_id<>r.run_id AND (x.run_order>r.run_order OR x.finished=FALSE) %1$s)
                %1$s
                """.formatted(lock ? "FOR UPDATE" : ""), (rs, n) ->
                        item.suspendedRun().equals(rs.getString("run_id"))
                        && item.suspendedRun().equals(rs.getString("suspended_run_id"))
                        && item.session().equals(rs.getString("session_id")) && item.task().equals(rs.getString("wait_ref"))
                        && item.tool().equals(rs.getString("pending_tool_name"))
                        && matchesCall(item, rs.getString("pending_tool_call_id"), rs.getString("payload_json")),
                item.waitId(), ContinuationPayload.CURRENT_VERSION, item.initialRun(), item.session(),
                item.actor(), item.suspendedRun(), item.task());
        return runs.equals(List.of(true)) && item.deadline().isAfter(StorageTime.now());
    }

    private boolean matchesCall(Pending item, String callId, String encoded) {
        // Validate the suspended invocation without forwarding its transcript.
        var expected = new ChatSessionLinks.Operations(item.planId(), item.version(), item.actor(), item.incidentId(),
                item.initialRun(), item.origin());
        try {
            var payload = store.read(encoded, ContinuationPayload.class);
            return payload != null && item.invocation().equals(payload.pendingInvocationId())
                    && payload.matchesApprovalCall(callId, item.tool(), item.session(), item.actor())
                    && new ChatSessionLinks(expected, null, false).equals(payload.turnState().links());
        } catch (IllegalStateException invalid) {
            return false;
        }
    }

    @EventListener
    public void waiting(ChatContinuationWaitingEvent event) {
        if (!"RISK_CONFIRMATION".equals(event.waitKind()) || event.sessionId() == null || event.sessionId().isBlank()) return;
        process(" AND w.session_id=? AND w.user_id=? AND w.wait_ref=?", event.sessionId(), event.userId(), event.waitRef());
    }

    // Recover missed events and apply owner changes to requests already waiting for approval.
    @Scheduled(fixedDelayString = "${ai.ops.auto-approve.interval-ms:15000}")
    public void reconcile() {
        process(" ORDER BY c.created_at");
    }

    private void process(String filter, Object... parameters) {
        var pending = store.jdbc.query(WAITING.formatted("") + filter, PENDING, parameters);
        for (Pending item : pending) {
            try {
                // Skip stale waits without holding a plan lock across confirmForOpsPlan's separate transaction.
                if (eligible(item, store.plan(item.planId(), false), false)) {
                    confirmations.getObject().confirmForOpsPlan(item.task(), item.actor());
                }
            } catch (BusinessException rejected) {
                if (rejected.getCode() != 409) log.warn("AI Ops approval declined task={} code={}", item.task(), rejected.getCode());
            } catch (RuntimeException failed) {
                log.warn("AI Ops approval failed task={} exception={}", item.task(), failed.getClass().getSimpleName());
            }
        }
    }
}
