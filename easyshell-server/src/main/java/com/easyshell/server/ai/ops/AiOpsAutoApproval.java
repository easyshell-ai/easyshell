package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.service.ChatContinuationWaitingEvent;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.service.DispatchConfirmationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** A plan owner's opt-in applies only to the plan's suspended collector and repair requests. */
@Component
@RequiredArgsConstructor
@Slf4j
public class AiOpsAutoApproval {
    private final AiOpsStore store;
    private final ObjectProvider<DispatchConfirmationService> confirmations;

    private static final String WAITING = """
            SELECT c.pending_task_id,c.submitted_by,c.risk_level,s.plan_id,s.plan_version,p.definition_json
            FROM ai_chat_continuation w
            JOIN dispatch_confirmation c ON c.pending_task_id=w.wait_ref AND c.submitted_by=w.user_id
            JOIN ai_ops_start s ON s.session_id=w.session_id AND s.actor_id=c.submitted_by
            JOIN ai_ops_plan p ON p.id=s.plan_id AND p.actor_id=s.actor_id AND p.version=s.plan_version
            WHERE w.wait_kind='RISK_CONFIRMATION' AND w.state='WAITING'
              AND (w.expires_at IS NULL OR w.expires_at>CURRENT_TIMESTAMP(6))
              AND c.status='pending' AND c.expires_at>CURRENT_TIMESTAMP(6)
              AND c.risk_level IN ('LOW','MEDIUM','HIGH') AND p.enabled=TRUE AND p.deleted=FALSE
              AND s.status IN ('RUNNING','WAITING') AND s.run_id IS NOT NULL
              AND ((s.incident_id IS NULL AND NOT EXISTS (
                    SELECT 1 FROM ai_ops_start newer WHERE newer.plan_id=s.plan_id
                      AND newer.incident_id IS NULL AND newer.start_order>s.start_order))
                OR EXISTS (SELECT 1 FROM ai_ops_incident i WHERE i.id=s.incident_id AND i.plan_id=s.plan_id
                      AND i.session_id=s.session_id AND i.actor_id=s.actor_id AND i.status='FIRING'))
              AND ((c.source='ai_ops_collector' AND EXISTS (
                    SELECT 1 FROM ai_ops_collector_consent g WHERE g.pending_task_id=c.pending_task_id
                      AND g.plan_id=s.plan_id AND g.plan_version=s.plan_version AND g.completed=FALSE))
                OR (c.source='ai_ops' AND EXISTS (
                    SELECT 1 FROM ai_ops_repair_attempt a WHERE a.pending_task_id=c.pending_task_id
                      AND a.plan_id=s.plan_id AND a.session_id=s.session_id AND a.actor_id=s.actor_id
                      AND a.incident_id=s.incident_id AND a.state='PENDING')))
            """;

    /** Called with the signed confirmation locked. Serialize the decision against edits and revocation. */
    public boolean allows(DispatchConfirmation confirmation, DispatchSource source) {
        if (source == null || source.type() != DispatchSource.Type.CHAT_SESSION) return false;
        record Scope(long planId, long version) {}
        var scope = store.optional(WAITING + " AND c.pending_task_id=? AND c.submitted_by=? AND w.session_id=?", (rs, n) ->
                new Scope(rs.getLong("plan_id"), rs.getLong("plan_version")),
                confirmation.getPendingTaskId(), confirmation.getSubmittedBy(), source.id()).orElse(null);
        if (scope == null) return false;
        var plan = store.plan(scope.planId(), true);
        return plan.enabled() && plan.version() == scope.version() && confirmation.getSubmittedBy() == plan.actorId()
                && plan.definition().approvalLevels().contains(confirmation.getRiskLevel());
    }

    @EventListener
    public void waiting(ChatContinuationWaitingEvent event) {
        if (!"RISK_CONFIRMATION".equals(event.waitKind()) || !AiOpsSessionTools.isOpsSessionId(event.sessionId())) return;
        process(" AND w.session_id=? AND w.wait_ref=?", event.sessionId(), event.waitRef());
    }

    // Recover missed events and apply owner changes to requests already waiting for approval.
    @Scheduled(fixedDelayString = "${ai.ops.auto-approve.interval-ms:15000}")
    public void reconcile() {
        process(" ORDER BY c.created_at");
    }

    private record Pending(String task, long actor, String risk, String definition) {}

    private void process(String filter, Object... parameters) {
        var pending = store.jdbc.query(WAITING + filter, (rs, n) -> new Pending(rs.getString("pending_task_id"),
                rs.getLong("submitted_by"), rs.getString("risk_level"), rs.getString("definition_json")), parameters);
        for (Pending item : pending) {
            try {
                var definition = store.read(item.definition(), AiOpsModels.PlanInput.class);
                if (definition.approvalLevels().contains(item.risk())) {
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
