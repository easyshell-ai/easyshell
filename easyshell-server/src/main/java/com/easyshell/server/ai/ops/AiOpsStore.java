package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.easyshell.server.ai.ops.AiOpsModels.*;

@Component
@RequiredArgsConstructor
class AiOpsStore {
    boolean validCollectorTrial(long probeId, RuleInput definition) {
        return optional("""
                SELECT r.status,r.result_json
                FROM monitor_probe p JOIN monitor_probe_run r ON r.probe_id=p.id AND r.probe_version=p.version
                WHERE p.id=? AND p.managed=TRUE AND p.retired_at IS NULL AND p.enabled=FALSE
                ORDER BY r.id DESC LIMIT 1
                """, (rs, n) -> "HEALTHY".equals(rs.getString(1))
                && AiOpsCollectors.validReading(definition, read(rs.getString(2), com.fasterxml.jackson.databind.JsonNode.class)),
                probeId).orElse(false);
    }

    final JdbcTemplate jdbc;
    private final ObjectMapper json;

    record PlanRow(long id, long actorId, long version, boolean deleted, String reconciliationError,
                   PlanInput definition, LocalDateTime createdAt, LocalDateTime updatedAt) {
        boolean enabled() { return definition.enabled() && !deleted; }
        List<String> networkTargets() { return definition.networkTargets() == null ? List.of() : definition.networkTargets(); }
    }

    record RuleRow(long id, long planId, long version, long probeRevision, boolean locked, boolean deleted,
                   RuleInput definition) {
        boolean enabled() { return definition.enabled() && !deleted; }
    }

    record NetworkRow(long planId, long probeId, long version, boolean linked, String agentId, Long generation) {}
    record StartRow(String sessionId, long planId, long planVersion, Long incidentId, long actorId, String runId,
                    String status, String error, String token) {
        Start view() { return new Start(sessionId, runId, status, error); }
    }

    record IncidentRow(long id, long planId, Long ruleId, long probeId, long bindingVersion, long actorId,
                       String status, String target, String agentId, Long generation, String observationAgentId,
                       Long observationGeneration, String sessionId, String previousSessionId, Evidence trigger,
                       Evidence latest, Evidence recovery, Trend trend, LocalDateTime startedAt, LocalDateTime updatedAt,
                       LocalDateTime recoveredAt) {
         Incident view(Start start, List<RelatedEvidence> relatedEvidence, String repairStatus) {
            return new Incident(id, planId, ruleId, probeId, status, target, agentId, agentId, generation,
                    observationAgentId, observationGeneration, sessionId, previousSessionId, start, trigger,
                     latest, recovery, trend, startedAt, updatedAt, recoveredAt, relatedEvidence, repairStatus);
        }
    }

    PlanRow plan(long id, boolean lock) {
        return findPlan(id, lock)
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND"));
    }

    Optional<PlanRow> findPlan(long id, boolean lock) {
        return optional("SELECT * FROM ai_ops_plan WHERE id=?" + (lock ? " FOR UPDATE" : ""), this::plan, id);
    }

    Optional<PlanRow> lockPlanForSend(long id) {
        return optional("SELECT * FROM ai_ops_plan WHERE id=? FOR UPDATE SKIP LOCKED", this::plan, id);
    }

    List<PlanRow> plans() {
        return jdbc.query("SELECT * FROM ai_ops_plan WHERE deleted=FALSE ORDER BY id DESC", this::plan);
    }

    private PlanRow plan(ResultSet rs, int n) throws SQLException {
        return new PlanRow(rs.getLong("id"), rs.getLong("actor_id"), rs.getLong("version"), rs.getBoolean("deleted"),
                rs.getString("reconciliation_error"), read(rs.getString("definition_json"), PlanInput.class),
                time(rs, "created_at"), time(rs, "updated_at"));
    }

    RuleRow rule(long planId, long id) {
        return rule(planId, id, false);
    }

    RuleRow rule(long planId, long id, boolean lock) {
        return optional("SELECT * FROM ai_ops_rule WHERE plan_id=? AND id=?" + (lock ? " FOR UPDATE" : ""),
                this::rule, planId, id)
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_RULE_NOT_FOUND"));
    }

    List<RuleRow> rules(long planId) {
        return rules(planId, false);
    }

    List<RuleRow> rules(long planId, boolean lock) {
        return jdbc.query("SELECT * FROM ai_ops_rule WHERE plan_id=? ORDER BY id" + (lock ? " FOR UPDATE" : ""),
                this::rule, planId);
    }

    private RuleRow rule(ResultSet rs, int n) throws SQLException {
        return new RuleRow(rs.getLong("id"), rs.getLong("plan_id"), rs.getLong("version"),
                rs.getLong("probe_revision"), rs.getBoolean("locked"), rs.getBoolean("deleted"),
                read(rs.getString("definition_json"), RuleInput.class));
    }

    List<Change> changes(long ruleId) {
        return jdbc.query("SELECT * FROM ai_ops_rule_change WHERE rule_id=? ORDER BY version DESC LIMIT 100",
                this::change, ruleId);
    }

    Optional<Change> change(long ruleId, long version) {
        return optional("SELECT * FROM ai_ops_rule_change WHERE rule_id=? AND version=?", this::change, ruleId, version);
    }

    private Change change(ResultSet rs, int n) throws SQLException {
        RuleInput definition = read(rs.getString("definition_json"), RuleInput.class);
        return new Change(rs.getLong("version"), rs.getString("action"), rs.getLong("actor_id"),
                rs.getString("source_session_id"), rs.getString("reason"), time(rs, "changed_at"),
                definition, AiOpsCollectors.unit(definition));
    }

    List<Instance> instances(long ruleId) {
        return jdbc.query("SELECT * FROM ai_ops_rule_instance WHERE rule_id=? ORDER BY agent_id", this::instance, ruleId);
    }

    /** Keep live rows to retire departed hosts, and retired rows only where a host might rejoin. */
    Map<Long, Map<String, Instance>> reconciliationInstances(long planId, Set<String> hosts) {
        String returning = hosts.isEmpty() ? "" : " OR (r.deleted=FALSE AND i.agent_id IN ("
                + String.join(",", java.util.Collections.nCopies(hosts.size(), "?")) + "))";
        var args = new ArrayList<Object>();
        args.add(planId);
        args.addAll(hosts);
        var instances = new HashMap<Long, Map<String, Instance>>();
        jdbc.query("""
                SELECT i.* FROM ai_ops_rule_instance i JOIN ai_ops_rule r ON r.id=i.rule_id AND r.plan_id=i.plan_id
                WHERE i.plan_id=? AND (i.status<>'RETIRED'%s) ORDER BY i.rule_id,i.agent_id
                """.formatted(returning), rs -> {
            var row = instance(rs, 0);
            instances.computeIfAbsent(rs.getLong("rule_id"), id -> new LinkedHashMap<>()).put(row.agentId(), row);
        }, args.toArray());
        return instances;
    }

    record TrialSample(String status, String errorCode, LocalDateTime startedAt, LocalDateTime finishedAt,
                       LocalDateTime leaseUntil, String metrics) {}

    record InstanceState(long ruleId, Instance instance, Long probeVersion, boolean probeEnabled,
                         String script, TrialSample sample) {}

    List<InstanceState> ruleInstanceStates(PlanRow plan, Long ruleId) {
        return jdbc.query("""
                SELECT i.*,p.version AS probe_version,p.enabled AS probe_enabled,p.script_content,
                       r.status AS run_status,r.error_code,r.started_at,r.finished_at,r.lease_until,r.result_json
                FROM ai_ops_rule_instance i
                JOIN ai_ops_rule ar ON ar.id=i.rule_id AND ar.plan_id=i.plan_id
                LEFT JOIN monitor_probe p ON p.id=i.probe_id AND p.managed=TRUE AND p.retired_at IS NULL
                    AND p.kind='SHELL' AND p.created_by=? AND p.target_agent_id=i.agent_id
                    AND p.target_generation=i.generation AND ar.probe_revision=i.rule_version
                LEFT JOIN monitor_probe_run r ON i.status='PAUSED' AND p.enabled=FALSE AND r.id=(
                    SELECT MAX(sample.id) FROM monitor_probe_run sample
                    WHERE sample.probe_id=p.id AND sample.probe_version=p.version
                )
                WHERE i.plan_id=?
                """ + (ruleId == null ? "" : " AND i.rule_id=?") + " ORDER BY i.agent_id", (rs, n) -> {
                    String status = rs.getString("run_status");
                    var run = status == null ? null : new TrialSample(status, rs.getString("error_code"),
                            time(rs, "started_at"), time(rs, "finished_at"), time(rs, "lease_until"),
                            rs.getString("result_json"));
                    return new InstanceState(rs.getLong("rule_id"), instance(rs, n), rs.getObject("probe_version", Long.class),
                            rs.getBoolean("probe_enabled"), rs.getString("script_content"), run);
                }, ruleId == null ? new Object[] {plan.actorId(), plan.id()}
                        : new Object[] {plan.actorId(), plan.id(), ruleId});
    }

    boolean validTrialReading(RuleInput definition, String metrics) {
        try {
            return AiOpsCollectors.validReading(definition, json.readTree(metrics));
        } catch (JsonProcessingException invalid) {
            return false;
        }
    }

    Optional<Instance> instance(long planId, long ruleId, long probeId) {
        return optional("SELECT * FROM ai_ops_rule_instance WHERE plan_id=? AND rule_id=? AND probe_id=?",
                this::instance, planId, ruleId, probeId);
    }

    private Instance instance(ResultSet rs, int n) throws SQLException {
        return new Instance(rs.getString("agent_id"), rs.getLong("generation"), rs.getLong("probe_id"),
                rs.getLong("rule_version"), rs.getString("status"));
    }

    List<NetworkRow> legacyNetwork(long planId) {
        return jdbc.query("""
                SELECT n.* FROM ai_ops_network_probe n
                WHERE n.plan_id=? AND NOT EXISTS (SELECT 1 FROM ai_ops_native_monitor m WHERE m.probe_id=n.probe_id)
                  AND NOT EXISTS (SELECT 1 FROM ai_ops_network_reuse r WHERE r.plan_id=n.plan_id AND r.probe_id=n.probe_id)
                """, this::mapNetwork, planId);
    }

    boolean permitsNetworkReuse(PlanRow plan, long probeId, long probeVersion) {
        return optional("""
                SELECT probe_version,endpoint FROM ai_ops_network_reuse WHERE plan_id=? AND probe_id=?
                """, (rs, n) -> rs.getLong(1) == probeVersion && plan.networkTargets().contains(rs.getString(2)),
                plan.id(), probeId).orElse(true);
    }

    Optional<NetworkRow> network(long planId, long probeId) {
        return optional("SELECT * FROM ai_ops_network_probe WHERE plan_id=? AND probe_id=?",
                this::mapNetwork, planId, probeId);
    }

    NetworkRow mapNetwork(ResultSet rs, int n) throws SQLException {
        return new NetworkRow(rs.getLong("plan_id"), rs.getLong("probe_id"), rs.getLong("link_version"),
                rs.getBoolean("linked"), rs.getString("agent_id"), rs.getObject("generation", Long.class));
    }

    record NativeRow(long probeId, long planId, long version, long probeVersion, String endpoint,
                     NativeMonitorInput definition, boolean locked, boolean retired, Long trialAfterRunId,
                     boolean desiredEnabled, PlanMonitor monitor) {}

    private static final String NATIVE_MONITOR = """
            SELECT m.*,p.name,p.kind,p.enabled,p.interval_seconds,p.alert_json,p.config_json
            FROM ai_ops_native_monitor m JOIN monitor_probe p ON p.id=m.probe_id
            """;

    List<NativeRow> nativeMonitors(long planId) {
        return jdbc.query(NATIVE_MONITOR + "WHERE m.plan_id=? AND m.retired=FALSE ORDER BY m.probe_id",
                this::nativeMonitor, planId);
    }

    Optional<NativeRow> nativeMonitor(long planId, long probeId) {
        return optional(NATIVE_MONITOR + "WHERE m.plan_id=? AND m.probe_id=?", this::nativeMonitor, planId, probeId);
    }

    private NativeRow nativeMonitor(ResultSet rs, int n) throws SQLException {
        long probeId = rs.getLong("probe_id");
        String endpoint = rs.getString("endpoint");
        var monitor = new PlanMonitor(probeId, rs.getString("name"), rs.getString("kind"), endpoint,
                rs.getBoolean("enabled"), true, rs.getInt("interval_seconds"),
                rs.getString("alert_json"), rs.getString("config_json"), null);
        return new NativeRow(probeId, rs.getLong("plan_id"), rs.getLong("version"),
                rs.getLong("probe_version"), endpoint,
                read(rs.getString("definition_json"), NativeMonitorInput.class), rs.getBoolean("locked"),
                rs.getBoolean("retired"), rs.getObject("trial_after_run_id", Long.class),
                rs.getBoolean("desired_enabled"), monitor);
    }

    List<NativeMonitorChange> nativeChanges(long probeId) {
        return jdbc.query("""
                SELECT * FROM ai_ops_native_monitor_change WHERE probe_id=? ORDER BY version DESC LIMIT 100
                """, (rs, n) -> new NativeMonitorChange(rs.getLong("version"), rs.getLong("probe_version"),
                rs.getString("action"), rs.getLong("actor_id"), rs.getString("source_session_id"),
                rs.getString("reason"), read(rs.getString("definition_json"), NativeMonitorInput.class),
                read(rs.getString("trial_json"), MonitorSample.class), time(rs, "changed_at")), probeId);
    }

    MonitorSample nativeSample(NativeRow row) {
        return optional("""
                SELECT id,status,finished_at,error_code,result_json,trusted
                FROM monitor_probe_run WHERE probe_id=? AND probe_version=? ORDER BY id DESC LIMIT 1
                """, (rs, n) -> new MonitorSample(row.probeId(), row.probeVersion(), rs.getLong("id"),
                rs.getString("status"), rs.getBoolean("trusted"), time(rs, "finished_at"),
                rs.getString("error_code"), read(rs.getString("result_json"), JsonNode.class)),
                row.probeId(), row.probeVersion()).orElse(null);
    }

    Optional<StartRow> start(String session) {
        return start(session, false);
    }

    Optional<StartRow> start(String session, boolean lock) {
        return optional("SELECT * FROM ai_ops_start WHERE session_id=?" + (lock ? " FOR UPDATE" : ""), this::mapStart, session);
    }

    Optional<StartRow> latestConfiguration(long planId) {
        return optional("""
                SELECT * FROM ai_ops_start WHERE plan_id=? AND incident_id IS NULL
                ORDER BY start_order DESC LIMIT 1
                """, this::mapStart, planId);
    }

    String queue(long planId, long planVersion, long actorId, Long incidentId, String sessionId) {
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id, plan_id, plan_version, incident_id, actor_id, status)
                VALUES(?, ?, ?, ?, ?, 'PENDING')
                """, sessionId, planId, planVersion, incidentId, actorId);
        return sessionId;
    }

    private StartRow mapStart(ResultSet rs, int n) throws SQLException {
        return new StartRow(rs.getString("session_id"), rs.getLong("plan_id"), rs.getLong("plan_version"),
                rs.getObject("incident_id", Long.class), rs.getLong("actor_id"), rs.getString("run_id"),
                rs.getString("status"), rs.getString("error"), rs.getString("claim_token"));
    }

    static String newSession(boolean incident) {
        return (incident ? "ops_incident_" : "ops_config_") + UUID.randomUUID();
    }

    Optional<IncidentRow> incident(long id) {
        return incident(id, false);
    }

    Optional<IncidentRow> incident(long id, boolean lock) {
        return optional("SELECT * FROM ai_ops_incident WHERE id=?" + (lock ? " FOR UPDATE" : ""), this::mapIncident, id);
    }

    record IncidentListRow(IncidentRow incident, String repairStatus) {}

    private static final String LATEST_REPAIR = """
                LEFT JOIN ai_ops_repair_attempt a ON a.id=(
                    SELECT MAX(attempt.id) FROM ai_ops_repair_attempt attempt WHERE attempt.incident_id=i.id
                )
                """;

    private static String incidentScope(Long planId, String hostId, String repairStatus, List<Object> args) {
        StringBuilder sql = new StringBuilder(" WHERE 1=1");
        if (planId != null) {
            sql.append(" AND i.plan_id=?");
            args.add(planId);
        }
        if (hostId != null && !hostId.isBlank()) {
            sql.append(" AND i.agent_id=?");
            args.add(hostId);
        }
        if (repairStatus != null && !repairStatus.isBlank()) {
            sql.append(" AND a.state=?");
            args.add(repairStatus);
        }
        return sql.toString();
    }

    Map<String, Long> incidentCounts(Long planId, String hostId, String repairStatus) {
        var args = new java.util.ArrayList<>();
        String sql = "SELECT i.status, COUNT(*) FROM ai_ops_incident i "
                + (repairStatus == null || repairStatus.isBlank() ? "" : LATEST_REPAIR)
                + incidentScope(planId, hostId, repairStatus, args) + " GROUP BY i.status";
        Map<String, Long> result = new java.util.HashMap<>();
        jdbc.query(sql, rs -> { result.put(rs.getString(1), rs.getLong(2)); }, args.toArray());
        return result;
    }

    List<IncidentListRow> incidents(Long planId, String hostId, String repairStatus, String eventStatus, int limit, long offset) {
        var args = new java.util.ArrayList<>();
        String sql = "SELECT i.*, a.state AS repair_status FROM ai_ops_incident i " + LATEST_REPAIR
                + incidentScope(planId, hostId, repairStatus, args);
        if (eventStatus != null) {
            sql += " AND i.status=?";
            args.add(eventStatus);
        }
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql + " ORDER BY i.id DESC LIMIT ? OFFSET ?", (rs, n) -> new IncidentListRow(mapIncident(rs, n),
                rs.getString("repair_status")), args.toArray());
    }

    private IncidentRow mapIncident(ResultSet rs, int n) throws SQLException {
        return new IncidentRow(rs.getLong("id"), rs.getLong("plan_id"), rs.getObject("rule_id", Long.class),
                rs.getLong("probe_id"), rs.getLong("binding_version"), rs.getLong("actor_id"), rs.getString("status"),
                rs.getString("target"), rs.getString("agent_id"), rs.getObject("generation", Long.class),
                rs.getString("observation_agent_id"), rs.getObject("observation_generation", Long.class),
                rs.getString("session_id"), rs.getString("previous_session_id"),
                read(rs.getString("trigger_json"), Evidence.class), read(rs.getString("latest_json"), Evidence.class),
                read(rs.getString("recovery_json"), Evidence.class), read(rs.getString("trend_json"), Trend.class),
                time(rs, "started_at"), time(rs, "updated_at"), time(rs, "recovered_at"));
    }

    Optional<Evidence> latest(IncidentRow incident) {
        return optional("""
                SELECT latest_json FROM ai_ops_signal_state
                WHERE plan_id=? AND probe_id=? AND incident_id=?
                """, (rs, n) -> read(rs.getString(1), Evidence.class),
                incident.planId(), incident.probeId(), incident.id());
    }

    void initializeSignal(long planId, long planVersion, long probeId) {
        jdbc.update("""
                INSERT INTO ai_ops_signal_state(plan_id,plan_version,probe_id) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE probe_id=probe_id
                """, planId, planVersion, probeId);
    }

    void retire(long planId, long probeId) {
        jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=? AND probe_id=? AND status='FIRING'
                """, planId, probeId);
    }

    void retireHost(long planId, String agentId, long generation) {
        jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=? AND agent_id=? AND generation=? AND status='FIRING'
                """, planId, agentId, generation);
    }

    void retireManaged(long planId, long probeId) {
        jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=? AND probe_id=? AND status='FIRING'
                    AND NOT EXISTS (SELECT 1 FROM ai_ops_fault_signal s WHERE s.incident_id=ai_ops_incident.id)
                    AND NOT EXISTS (
                        SELECT 1 FROM ai_ops_rule r JOIN ai_ops_rule_instance i ON i.rule_id=r.id
                        WHERE r.plan_id=ai_ops_incident.plan_id AND r.related_rule_id=ai_ops_incident.rule_id
                            AND r.deleted=FALSE AND i.agent_id=ai_ops_incident.agent_id
                            AND i.generation=ai_ops_incident.generation AND i.status<>'RETIRED')
                """, planId, probeId);
    }

    <T> Optional<T> optional(String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(sql, mapper, args).stream().findFirst();
    }

    long insert(String sql, Object... args) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, new String[]{"id"});
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement;
        }, keys);
        return keys.getKey().longValue();
    }

    String json(Object value) {
        if (value == null) return null;
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot serialize AI ops data", error);
        }
    }

    <T> T read(String value, Class<T> type) {
        if (value == null) return null;
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot read AI ops data", error);
        }
    }

    static LocalDateTime time(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class);
    }
}
