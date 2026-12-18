package com.easyshell.server.ai.ops.interaction;

import com.easyshell.server.ai.ops.AiOpsModels.PlanInput;
import com.easyshell.server.ai.ops.interaction.AiOpsNotifications.Notice;
import com.easyshell.server.ai.ops.repair.AiOpsRepairOutcome;
import com.easyshell.server.ai.service.NoticeEvent;
import com.easyshell.server.ai.service.NoticeEvent.Code;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/** Derives notifications from durable waiting states, including after a restart. */
@Component
@RequiredArgsConstructor
public class AiOpsNoticeProjection {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AiOpsNotifications notices;

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void projectRepairOutcome(AiOpsRepairOutcome outcome) {
        List<String> definitions = jdbc.queryForList(
                "SELECT definition_json FROM ai_ops_plan WHERE id=?", String.class, outcome.planId());
        if (definitions.isEmpty()) return;
        PlanInput plan = plan(definitions.get(0));
        if (outcome.state() == AiOpsRepairOutcome.State.VERIFIED
                && (plan == null || !Boolean.TRUE.equals(plan.notifyCompleted()))) return;
        Code code = switch (outcome.state()) {
            case UNKNOWN -> Code.OPS_REPAIR_UNKNOWN;
            case VERIFIED -> Code.OPS_REPAIR_VERIFIED;
            case NOT_VERIFIED -> Code.OPS_REPAIR_NOT_VERIFIED;
            case FAILED -> Code.OPS_REPAIR_FAILED;
        };
        String title = switch (outcome.state()) {
            case UNKNOWN -> "AI Ops repair outcome is unknown";
            case VERIFIED -> "AI Ops repair passed verification";
            case NOT_VERIFIED -> "AI Ops repair did not pass verification";
            case FAILED -> "AI Ops repair failed";
        };
        notices.queue(new Notice(outcome.incidentId(), outcome.actorId(), outcome.sessionId(),
                new NoticeEvent(code, new NoticeEvent.Repair(outcome.taskId())),
                "repair:" + outcome.attemptId(), title, "Task: " + outcome.taskId(), channels(plan)));
    }

    @Scheduled(fixedDelay = 5000)
    public void projectWaiting() {
        queue(Code.OPS_APPROVAL_PENDING, "AI Ops is awaiting approval", """
                SELECT i.id,i.actor_id,i.session_id,c.pending_task_id AS event_key,i.target AS detail,p.definition_json
                FROM ai_chat_continuation w JOIN dispatch_confirmation c ON c.pending_task_id=w.wait_ref
                JOIN ai_ops_incident i ON i.session_id=w.session_id JOIN ai_ops_plan p ON p.id=i.plan_id
                WHERE w.wait_kind='RISK_CONFIRMATION' AND w.state='WAITING' AND c.source='ai_ops'
                    AND c.status='pending' AND c.expires_at>CURRENT_TIMESTAMP(6)
                    AND i.status='FIRING'
                    AND NOT EXISTS (SELECT 1 FROM ai_ops_notice n WHERE n.incident_id=i.id
                        AND n.notice_type='APPROVAL' AND n.event_key=c.pending_task_id AND n.channel='inapp')
                ORDER BY c.created_at LIMIT 25
                """);
        queue(Code.OPS_QUESTION_PENDING, "AI Ops needs your answer", """
                SELECT i.id,i.actor_id,i.session_id,q.id AS event_key,q.question_text AS detail,p.definition_json
                FROM ai_chat_question q JOIN ai_ops_incident i ON i.session_id=q.session_id
                JOIN ai_ops_plan p ON p.id=i.plan_id
                WHERE q.state='PENDING' AND q.expires_at>CURRENT_TIMESTAMP(6)
                    AND i.status='FIRING'
                    AND NOT EXISTS (SELECT 1 FROM ai_ops_notice n WHERE n.incident_id=i.id
                        AND n.notice_type='QUESTION' AND n.event_key=q.id AND n.channel='inapp')
                ORDER BY q.created_at LIMIT 25
                """);
        queue(Code.OPS_START_FAILED, "AI Ops investigation could not start", """
                SELECT i.id,i.actor_id,i.session_id,s.session_id AS event_key,i.target AS detail,p.definition_json
                FROM ai_ops_start s JOIN ai_ops_incident i ON i.id=s.incident_id JOIN ai_ops_plan p ON p.id=i.plan_id
                WHERE s.status='FAILED' AND s.run_id IS NULL AND i.status='FIRING'
                    AND NOT EXISTS (SELECT 1 FROM ai_ops_notice n WHERE n.incident_id=i.id
                        AND n.notice_type='FAILED' AND n.event_key=s.session_id AND n.channel='inapp')
                ORDER BY s.created_at LIMIT 25
                """);
        queue(Code.OPS_INVESTIGATION_INTERRUPTED, "AI Ops investigation was interrupted", """
                SELECT i.id,i.actor_id,i.session_id,r.run_id AS event_key,i.target AS detail,p.definition_json
                FROM ai_chat_run_snapshot r JOIN ai_ops_incident i ON i.session_id=r.session_id
                JOIN ai_ops_plan p ON p.id=i.plan_id
                WHERE r.status IN ('FAILED','INTERRUPTED') AND i.status='FIRING'
                    AND NOT EXISTS (SELECT 1 FROM ai_ops_notice n WHERE n.incident_id=i.id
                        AND n.notice_type='FAILED' AND n.event_key=r.run_id AND n.channel='inapp')
                ORDER BY r.run_id LIMIT 25
                """);
    }

    private void queue(Code code, String title, String query) {
        jdbc.query(query, (rs, row) -> new Notice(rs.getLong("id"), rs.getLong("actor_id"), rs.getString("session_id"),
                new NoticeEvent(code, null), rs.getString("event_key"), title, rs.getString("detail"),
                channels(plan(rs.getString("definition_json")))))
                .forEach(notices::queue);
    }

    private PlanInput plan(String definition) {
        try {
            return json.readValue(definition, PlanInput.class);
        } catch (JsonProcessingException malformed) {
            return null;
        }
    }

    private static List<String> channels(PlanInput plan) {
        return plan == null || plan.notifyChannels() == null ? List.of() : plan.notifyChannels();
    }
}
