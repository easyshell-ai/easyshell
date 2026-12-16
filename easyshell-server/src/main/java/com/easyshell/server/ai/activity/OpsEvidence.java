package com.easyshell.server.ai.activity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.easyshell.server.ai.activity.OpsHistoryQuery.*;

/** This projection is independent of current plan eligibility, session existence and chat visibility. */
@Component
final class OpsEvidence {
    static final String SUMMARY = """
            i.id,i.status,i.started_at,i.recovered_at,i.agent_id,i.generation,i.plan_id,i.probe_id,
            s.status investigation,p.name plan_name,h.hostname,u.username owner_name,i.actor_id
            """;
    static final String NAMES = """
             LEFT JOIN ai_ops_plan p ON p.id=i.plan_id AND p.actor_id=i.actor_id
             LEFT JOIN sys_user u ON u.id=i.actor_id
             LEFT JOIN host_identity hi ON hi.agent_id=i.agent_id AND hi.generation=i.generation
             LEFT JOIN agent h ON h.id=hi.agent_id
            """;
    private static final Set<String> REASONS = Set.of("AI_OPS_ADMISSION_INTERRUPTED", "AI_OPS_NO_TARGET_HOSTS",
            "AI_OPS_MODEL_UNAVAILABLE", "AI_OPS_CHAT_START_FAILED", "AI_OPS_SCOPE_UNAVAILABLE",
            "AI_OPS_CHAT_RUN_FAILED", "AI_OPS_CHAT_RUN_INTERRUPTED", "AI_OPS_PLAN_CHANGED");
    private static final int ATTEMPTS = 12;
    private static final int RELATED = 20;
    private static final Duration TTL = Duration.ofMinutes(10);
    private record More(long actor, SiteReadContext.Origin origin, long id, long after, Instant expires) {}
    private final Cache<String, More> continuations = Caffeine.newBuilder().maximumSize(2048).expireAfterWrite(TTL).build();
    private final JdbcTemplate jdbc;
    private final OpsMeasurements measurements;

    OpsEvidence(JdbcTemplate jdbc, OpsMeasurements measurements) {
        this.jdbc = jdbc;
        this.measurements = measurements;
    }

    String hostId(String raw) {
        String id = measurements.key(raw);
        if (id == null) throw SiteQuery.invalid("HOST");
        return id;
    }

    Map<String, Object> summary(ResultSet rs) throws SQLException {
        var item = new LinkedHashMap<String, Object>();
        long id = rs.getLong("id");
        String plan = measurements.label(rs.getString("plan_name"));
        String hostname = measurements.label(rs.getString("hostname"));
        String agent = measurements.key(rs.getString("agent_id"));
        String label = hostname == null ? agent : hostname;
        item.put("ref", "ops:" + id);
        item.put("title", (plan == null ? "AI Ops" : plan) + (label == null ? "" : " · " + label) + " #" + id);
        item.put("status", allowed(INCIDENTS, rs.getString("status")));
        item.put("startedAt", time(rs, "started_at"));
        item.put("recoveredAt", time(rs, "recovered_at"));
        item.put("investigationStatus", allowed(INVESTIGATIONS, rs.getString("investigation")));
        item.put("hostId", agent);
        item.put("hostName", hostname);
        item.put("generation", rs.getObject("generation", Long.class));
        item.put("probeId", rs.getLong("probe_id"));
        item.put("planId", rs.getLong("plan_id"));
        item.put("planName", plan);
        item.put("planOwner", measurements.label(rs.getString("owner_name")));
        item.put("planOwnerId", rs.getLong("actor_id"));
        return item;
    }

    Map<String, Object> read(SiteReadContext context, String key) {
        String[] parts = key.split("~", -1);
        long id = incidentId(parts[0]);
        long after = 0;
        if (parts.length > 1) {
            var more = continuations.getIfPresent(parts[1]);
            if (parts.length != 2 || more == null || more.actor != context.actor() || more.id != id
                    || more.origin != context.origin() || !more.expires.isAfter(context.asOf())) {
                throw SiteQuery.invalid("CURSOR");
            }
            after = more.after;
        }
        var rows = jdbc.query("SELECT " + SUMMARY + """
                , i.rule_id,i.probe_version,i.binding_version,i.subscription_id,i.trigger_version,
                  i.observation_agent_id,i.observation_generation,s.created_at,s.plan_version,s.error,
                  CASE WHEN s.run_id IS NOT NULL THEN 1 ELSE 0 END admitted,
                  p.deleted,p.version,p.enabled,
                  CASE WHEN CHAR_LENGTH(i.trigger_json)<=65536 THEN i.trigger_json END trigger_data,
                  CASE WHEN CHAR_LENGTH(i.recovery_json)<=65536 THEN i.recovery_json END recovery_data,
                  CASE WHEN CHAR_LENGTH(i.latest_json)<=65536 THEN i.latest_json END latest_data
                 FROM ai_ops_incident i
                """ + START + NAMES + " WHERE i.id=?", (rs, n) -> {
            var item = summary(rs);
            item.put("ruleId", rs.getObject("rule_id", Long.class));
            item.put("probeVersion", rs.getLong("probe_version"));
            item.put("bindingVersion", rs.getLong("binding_version"));
            item.put("triggerVersion", rs.getObject("trigger_version", Long.class));
            item.put("triggerKind", rs.getObject("subscription_id") == null ? "MONITOR" : "SUBSCRIPTION");
            item.put("observationHostId", measurements.key(rs.getString("observation_agent_id")));
            item.put("observationGeneration", rs.getObject("observation_generation", Long.class));
            item.put("planStatusAsOf", rs.getObject("version") == null ? "NOT_RECORDED" :
                    rs.getBoolean("deleted") ? "DELETED" : rs.getBoolean("enabled") ? "ENABLED" : "DISABLED");
            item.put("planVersionAsOf", rs.getObject("version", Long.class));
            item.put("investigationPlanVersion", rs.getObject("plan_version", Long.class));
            item.put("investigationQueuedAt", time(rs, "created_at"));
            item.put("initialRunRecorded", rs.getBoolean("admitted"));
            item.put("investigationReason", allowed(REASONS, rs.getString("error")));
            var trigger = measurements.sample(rs.getString("trigger_data"));
            item.put("trigger", trigger);
            item.put("lastIncidentSample", measurements.sample(rs.getString("latest_data")));
            item.put("recovery", measurements.sample(rs.getString("recovery_data")));
            return new Incident(item, trigger);
        }, id);
        if (rows.isEmpty()) throw new BusinessException(404, "SITE_RECORD_UNAVAILABLE");
        var incident = rows.get(0);
        var result = incident.item;
        result.put("currentSample", measurements.current(id, incident.trigger, context.asOf()));
        var missing = new LinkedHashMap<String, String>();
        if (incident.trigger == null) missing.put("trigger", "EVIDENCE_UNAVAILABLE");
        if ("RECOVERED".equals(result.get("status")) && result.get("recoveredAt") == null) {
            missing.put("recoveredAt", "END_TIME_NOT_RECORDED");
        }
        if ("RETIRED".equals(result.get("status"))) missing.put("retiredAt", "END_TIME_NOT_RECORDED");
        var repairs = repairs(id, after);
        result.put("repairAttempts", repairs.stream().limit(ATTEMPTS).toList());
        if (repairs.size() > ATTEMPTS) {
            String token = UUID.randomUUID().toString();
            long last = (long) repairs.get(ATTEMPTS - 1).get("id");
            continuations.put(token, new More(context.actor(), context.origin(), id, last, context.asOf().plus(TTL)));
            result.put("nextRef", "ops:" + id + "~" + token);
            missing.put("repairAttempts", "MORE_AVAILABLE");
        }
        if (repairs.stream().anyMatch(a -> "VERIFIED".equals(a.get("state")) && a.get("verifiedAt") == null)) {
            missing.put("verifiedAt", "VERIFICATION_TIME_NOT_RECORDED");
        }
        var signals = signals(id);
        if (signals.size() > RELATED) missing.put("relatedSignals", "LIMIT_REACHED");
        result.put("relatedSignals", signals.stream().limit(RELATED).toList());
        var related = related(id);
        if (related.size() > RELATED) missing.put("relatedIncidents", "LIMIT_REACHED");
        result.put("relatedIncidents", related.stream().limit(RELATED).toList());
        result.put("coverage", missing.isEmpty() ? "COMPLETE" : "PARTIAL");
        if (!missing.isEmpty()) result.put("missing", missing);
        return result;
    }

    private record Incident(Map<String, Object> item, Map<String, Object> trigger) {}

    private List<Map<String, Object>> repairs(long id, long after) {
        return jdbc.query("""
                SELECT a.id,a.state,a.created_at,a.actor_id,op.username operator_name,
                       c.status approval,c.decided_at,c.decided_by,decider.username decision_name,
                       EXISTS (SELECT 1 FROM audit_log l WHERE l.resource_id=c.pending_task_id
                           AND l.resource_type='task' AND l.action='DISPATCH_CONFIRMATION_AUTO_APPROVE'
                           AND l.user_id=c.decided_by AND l.result='success') automated,
                       t.id task_id,t.status task_status,t.started_at dispatched_at,t.created_by,
                       principal.username principal_name,j.id job_id,j.status job_status,
                       d.state send_status,d.started_at send_at,d.result_status,d.result_exit_code,
                       COALESCE(d.finished_at,a.receipt_at) receipt_at,v.created_at verified_at,
                       CASE WHEN CHAR_LENGTH(a.send_before_json)<=65536 THEN a.send_before_json END prior_samples,
                       CASE WHEN CHAR_LENGTH(a.after_json)<=65536 THEN a.after_json END post_samples
                  FROM ai_ops_incident i
                """ + REPAIRS + """
                  LEFT JOIN sys_user op ON op.id=a.actor_id
                  LEFT JOIN sys_user decider ON decider.id=c.decided_by
                  LEFT JOIN sys_user principal ON principal.id=t.created_by
                 WHERE i.id=? AND a.id>?
                 ORDER BY a.id LIMIT ?
                """, (rs, n) -> {
            var attempt = new LinkedHashMap<String, Object>();
            String state = allowed(STATES, rs.getString("state"));
            attempt.put("id", rs.getLong("id"));
            attempt.put("state", state);
            attempt.put("status", state);
            attempt.put("createdAt", time(rs, "created_at"));
            attempt.put("operatedById", rs.getLong("actor_id"));
            attempt.put("operatedBy", measurements.label(rs.getString("operator_name")));
            var approval = rs.getString("approval");
            var decision = allowed(Set.of("approved", "rejected", "pending", "expired"), approval);
            attempt.put("approvalStatus", decision.toUpperCase(Locale.ROOT));
            attempt.put("decidedAt", time(rs, "decided_at"));
            if ("approved".equals(decision) || "rejected".equals(decision)) {
                var name = measurements.label(rs.getString("decision_name"));
                attempt.put("decidedById", rs.getObject("decided_by", Long.class));
                attempt.put("decidedBy", name);
                if ("approved".equals(decision)) attempt.put("approvedBy", name);
                if (rs.getBoolean("automated")) attempt.put("decisionSource", "OPS_PLAN");
            }
            attempt.put("taskId", measurements.key(rs.getString("task_id")));
            attempt.put("taskStatus", rs.getObject("task_status", Integer.class));
            attempt.put("dispatchedAt", time(rs, "dispatched_at"));
            attempt.put("executionPrincipal", measurements.label(rs.getString("principal_name")));
            attempt.put("jobId", measurements.key(rs.getString("job_id")));
            attempt.put("jobStatus", rs.getObject("job_status", Integer.class));
            attempt.put("sendStatus", allowed(Set.of("SEND_STARTED", "RESULT", "UNKNOWN"), rs.getString("send_status")));
            attempt.put("sendStartedAt", time(rs, "send_at"));
            attempt.put("receiptAt", time(rs, "receipt_at"));
            boolean receipt = "RESULT".equals(rs.getString("send_status")) && rs.getObject("receipt_at") != null;
            boolean success = receipt && rs.getInt("job_status") == 2 && rs.getInt("result_status") == 2
                    && Integer.valueOf(0).equals(rs.getObject("result_exit_code", Integer.class));
            attempt.put("receiptStatus", !receipt ? "UNCONFIRMED" : success ? "SUCCEEDED" : "FAILED");
            attempt.put("verificationStatus", switch (state) {
                case "VERIFIED", "NOT_VERIFIED", "VERIFYING" -> state;
                default -> "NOT_RECORDED";
            });
            attempt.put("verifiedAt", time(rs, "verified_at"));
            attempt.put("before", measurements.samples(rs.getString("prior_samples")));
            attempt.put("after", measurements.samples(rs.getString("post_samples")));
            return attempt;
        }, id, after, ATTEMPTS + 1);
    }

    private List<Map<String, Object>> signals(long id) {
        return jdbc.query("""
                SELECT rule_id,probe_id,probe_version,binding_version,recovered_at,
                       CASE WHEN CHAR_LENGTH(latest_json)<=65536 THEN latest_json END latest_data,
                       CASE WHEN CHAR_LENGTH(recovery_json)<=65536 THEN recovery_json END recovery_data
                  FROM ai_ops_fault_signal WHERE incident_id=? ORDER BY rule_id LIMIT ?
                """, (rs, n) -> {
            var signal = new LinkedHashMap<String, Object>();
            signal.put("ruleId", rs.getLong("rule_id"));
            signal.put("probeId", rs.getLong("probe_id"));
            signal.put("probeVersion", rs.getLong("probe_version"));
            signal.put("bindingVersion", rs.getLong("binding_version"));
            signal.put("recoveredAt", time(rs, "recovered_at"));
            signal.put("latest", measurements.sample(rs.getString("latest_data")));
            signal.put("recovery", measurements.sample(rs.getString("recovery_data")));
            return signal;
        }, id, RELATED + 1);
    }

    private List<Map<String, Object>> related(long id) {
        return jdbc.query("""
                SELECT other.id,other.status,other.started_at,other.recovered_at,other.probe_version,
                       other.binding_version,other.trigger_version,
                       CASE WHEN other.session_id=i.previous_session_id THEN 'PREVIOUS'
                            WHEN other.previous_session_id=i.session_id THEN 'RECURRENCE'
                            ELSE 'SAME_PROBE' END relation_kind
                  FROM ai_ops_incident i JOIN ai_ops_incident other ON other.plan_id=i.plan_id AND other.id<>i.id
                   AND COALESCE(other.agent_id,'')=COALESCE(i.agent_id,'')
                   AND COALESCE(other.generation,0)=COALESCE(i.generation,0)
                   AND (other.session_id=i.previous_session_id OR other.previous_session_id=i.session_id
                     OR (other.probe_id=i.probe_id AND other.target=i.target
                       AND COALESCE(other.observation_agent_id,'')=COALESCE(i.observation_agent_id,'')
                       AND COALESCE(other.observation_generation,0)=COALESCE(i.observation_generation,0)))
                 WHERE i.id=? ORDER BY CASE WHEN other.session_id=i.previous_session_id
                    OR other.previous_session_id=i.session_id THEN 0 ELSE 1 END,other.started_at DESC,other.id DESC LIMIT ?
                """, (rs, n) -> {
            var item = new LinkedHashMap<String, Object>();
            item.put("ref", "ops:" + rs.getLong("id"));
            item.put("relation", rs.getString("relation_kind"));
            item.put("status", allowed(INCIDENTS, rs.getString("status")));
            item.put("startedAt", time(rs, "started_at"));
            item.put("recoveredAt", time(rs, "recovered_at"));
            item.put("probeVersion", rs.getLong("probe_version"));
            item.put("bindingVersion", rs.getLong("binding_version"));
            item.put("triggerVersion", rs.getObject("trigger_version", Long.class));
            return item;
        }, id, RELATED + 1);
    }

    private static long incidentId(String text) {
        if (!text.matches("[1-9][0-9]{0,18}")) throw SiteQuery.invalid("REF");
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ignored) {
            throw SiteQuery.invalid("REF");
        }
    }

    private static String allowed(Collection<String> choices, String value) {
        return value != null && choices.contains(value) ? value : "NOT_RECORDED";
    }

    private static String time(ResultSet rs, String field) throws SQLException {
        return StorageTime.iso(rs.getObject(field, LocalDateTime.class));
    }
}
