package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter.PushReceipt;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static cn.hutool.crypto.digest.DigestUtil.sha256Hex;

/** Persist a single decision and its audience before any channel can be contacted. */
@Component
final class InspectionJournal {
    private static final String JOBS_FAILED = "JOBS_FAILED";

    enum Decision { SEND, SKIP, UNKNOWN }
    record Verdict(String severity, String coverage, String recommendation, Decision decision) {}
    private record Authorization(AiScheduledTask task, String failedExecutionId) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;

    InspectionJournal(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.json = json;
    }

    private static final BeanPropertyRowMapper<AiScheduledTask> DEFINITION =
            BeanPropertyRowMapper.newInstance(AiScheduledTask.class);

    AiScheduledTask analysisTask(AiInspectReport report, boolean expired) {
        var authorization = authorized(report, expired, null, null);
        return authorization == null ? null : authorization.task();
    }

    boolean canDeliver(AiInspectReport report, Verdict verdict, Map<String, PushReceipt> receipts) {
        return verdict.decision() == Decision.SEND && authorized(report, false, verdict, receipts) != null;
    }

    /** Recheck the execution principal and the exact frozen inputs, never redirect to edited settings. */
    private Authorization authorized(AiInspectReport report, boolean expired, Verdict verdict, Map<String, PushReceipt> receipts) {
        var matches = jdbc.query("""
                SELECT s.*,o.definition_snapshot_json,o.trigger_kind,o.requested_by,r.script_output,
                       o.error AS occurrence_error,o.task_id AS occurrence_task,b.task_id AS bound_task,
                       r.execution_task_id,t.id AS execution_id,
                       r.output_coverage,r.postprocess_config_json,r.postprocess_state,r.inspection_verdict,
                       r.notification_receipts,r.ai_analysis,r.analysis_deadline>CURRENT_TIMESTAMP(6) AS live
                FROM ai_schedule_occurrence o
                JOIN ai_inspect_report r ON r.id=o.report_id AND r.scheduled_task_id=o.scheduled_task_id
                JOIN ai_inspect_report_task_binding b ON b.report_id=r.id AND b.task_id=r.execution_task_id
                JOIN task t ON t.id=b.task_id AND t.source='scheduled' AND t.created_by=r.created_by
                JOIN ai_scheduled_task s ON s.id=o.scheduled_task_id AND s.created_by=r.created_by
                     AND s.definition_version=o.definition_version
                JOIN sys_user u ON u.id=r.created_by AND u.status=1
                WHERE r.id=? AND r.created_by=? AND r.scheduled_task_id=? AND r.execution_task_id=?
                  AND r.status=? AND o.planned_epoch IS NOT NULL AND o.task_id=r.execution_task_id
                  AND ((r.status='success' AND o.state='COMPLETED') OR (r.status='failed' AND o.state='FAILED'))
                """, (rs, n) -> {
            if (!Objects.equals(report.getScriptOutput(), rs.getString("script_output"))
                    || !Objects.equals(report.getOutputCoverage(), rs.getString("output_coverage"))
                    || !Objects.equals(report.getPostprocessConfigJson(), rs.getString("postprocess_config_json"))) return null;
            String phase = rs.getString("postprocess_state");
            if (verdict == null) {
                if (!"processing_unknown".equals(phase) || rs.getString("inspection_verdict") != null
                        || rs.getString("notification_receipts") != null || rs.getBoolean("live") == expired || rs.wasNull()) return null;
            } else if (!("notification_unknown".equals(phase) || "analysis_failed_notify_unknown".equals(phase))
                    || !encode(verdict).equals(rs.getString("inspection_verdict"))
                    || !encode(receipts).equals(rs.getString("notification_receipts"))
                    || !Objects.equals(report.getAiAnalysis(), rs.getString("ai_analysis"))) return null;
            var task = DEFINITION.mapRow(rs, n);
            String frozen = rs.getString("definition_snapshot_json");
            if (task == null || frozen == null || !ScheduledPostprocessConfig.snapshot(task).equals(report.getPostprocessConfigJson())) return null;
            try {
                var intent = json.readValue(frozen, ScheduledScriptIntent.class);
                if (intent == null || intent.trigger() == null || !ScheduleTrigger.matches(rs, intent.trigger())
                        || !intent.matches(task)) return null;
                return new Authorization(task, failedExecutionId(rs, report));
            } catch (JsonProcessingException malformed) {
                return null;
            }
        }, report.getId(), report.getCreatedBy(), report.getScheduledTaskId(), report.getExecutionTaskId(), report.getStatus());
        return matches.size() == 1 ? matches.get(0) : null;
    }

    // The SQL joins may be case-insensitive. Only an exact execution binding identifies a shared fault.
    private static String failedExecutionId(ResultSet row, AiInspectReport report) throws SQLException {
        if (!"failed".equals(report.getStatus()) || !JOBS_FAILED.equals(row.getString("occurrence_error"))) return null;
        String execution = row.getString("execution_id");
        return !execution.isBlank() && execution.equals(report.getExecutionTaskId())
                && execution.equals(row.getString("execution_task_id")) && execution.equals(row.getString("bound_task"))
                && execution.equals(row.getString("occurrence_task")) ? execution : null;
    }

    boolean commit(AiInspectReport report, Verdict verdict, List<String> channels, String phase, boolean expired) {
        Map<String, PushReceipt> pending = new LinkedHashMap<>();
        if (verdict.decision() == Decision.SEND) {
            for (String channel : channels) pending.put(channel, new PushReceipt(PushOutcome.UNKNOWN, Map.of()));
        }
        return Boolean.TRUE.equals(transaction.execute(tx -> {
            String deadline = expired ? "analysis_deadline<=CURRENT_TIMESTAMP(6)" : "analysis_deadline>CURRENT_TIMESTAMP(6)";
            if (jdbc.queryForList("SELECT id FROM ai_inspect_report WHERE id=? AND postprocess_state='processing_unknown' AND "
                    + deadline + " FOR UPDATE", Long.class, report.getId()).isEmpty()) return false;
            var authorization = authorized(report, expired, null, null);
            if (authorization == null) {
                invalidate(report.getId(), expired);
                return false;
            }
            int updated = jdbc.update("""
                    UPDATE ai_inspect_report SET postprocess_state=?,inspection_verdict=?,notification_receipts=?,
                        ai_analysis=?,analysis_deadline=NULL,updated_at=CURRENT_TIMESTAMP(6)
                    WHERE id=? AND postprocess_state='processing_unknown' AND inspection_verdict IS NULL
                      AND status=? AND execution_task_id=? AND created_by=? AND scheduled_task_id=? AND
                    """ + deadline, phase, encode(verdict), encode(pending), report.getAiAnalysis(), report.getId(),
                    report.getStatus(), report.getExecutionTaskId(), report.getCreatedBy(), report.getScheduledTaskId());
            if (updated != 1) return false;
            if (verdict.decision() == Decision.UNKNOWN) issue(report, authorization.failedExecutionId());
            return true;
        }));
    }

    void invalidate(long id, boolean expired) {
        jdbc.update("""
                UPDATE ai_inspect_report SET postprocess_state='failed_unknown',analysis_deadline=NULL,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND postprocess_state='processing_unknown' AND (analysis_deadline<=CURRENT_TIMESTAMP(6))=?
                """, id, expired);
    }

    private void issue(AiInspectReport report, String failedExecutionId) {
        String kind = "INSPECTION_DECISION_UNKNOWN";
        String schedule = report.getScheduledTaskId().toString();
        String fault = failedExecutionId == null ? "report:" + report.getId() : JOBS_FAILED + ":" + sha256Hex(failedExecutionId);
        String key = "inspection-decision:" + report.getCreatedBy() + ":" + schedule + ":" + fault;
        jdbc.update("""
                INSERT INTO ai_chat_notification(id,user_id,request_id,kind,title,body,dedupe_key)
                VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE id=id
                """, UUID.randomUUID().toString(), report.getCreatedBy(), report.getId().toString(), kind, kind,
                schedule, key);
    }

    void record(AiInspectReport report, Map<String, PushReceipt> outcomes, String finalState) {
        if (jdbc.update("""
                UPDATE ai_inspect_report SET notification_receipts=?,postprocess_state=COALESCE(?,postprocess_state),
                       updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND execution_task_id=? AND created_by=? AND scheduled_task_id=?
                  AND postprocess_state IN ('notification_unknown','analysis_failed_notify_unknown')
                """, encode(outcomes), finalState, report.getId(), report.getExecutionTaskId(), report.getCreatedBy(),
                report.getScheduledTaskId()) != 1) throw new IllegalStateException("Inspection claim changed");
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid inspection facts", invalid);
        }
    }
}
