package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.query.ListQuery;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.ops.repair.AiOpsRepairResults;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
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
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    void configurationChanged(long planId) {
        if (events != null) events.publishEvent(new OpsConfigurationChanged(planId));
    }

    record PlanRow(long id, long actorId, long version, boolean deleted, String reconciliationError,
                   PlanInput definition, LocalDateTime createdAt, LocalDateTime updatedAt,
                   boolean active, boolean wakeEnabled, long wakeVersion, long approvalRevision) {
        PlanRow(long id, long actorId, long version, boolean deleted, String reconciliationError,
                PlanInput definition, LocalDateTime createdAt, LocalDateTime updatedAt) {
            this(id, actorId, version, deleted, reconciliationError, definition, createdAt, updatedAt, true, true, 1, 0);
        }
        boolean enabled() { return active && Boolean.TRUE.equals(definition.enabled()) && !deleted; }
        List<String> networkTargets() { return definition.networkTargets() == null ? List.of() : definition.networkTargets(); }
    }

    record RuleRow(long id, long planId, long version, long probeRevision, boolean locked, boolean deleted,
                   RuleInput definition) {
        boolean enabled() { return definition.enabled() && !deleted; }
    }

    record NetworkRow(long planId, long probeId, long version, boolean linked, String agentId, Long generation) {}
    record StartRow(String sessionId, long planId, long planVersion, Long incidentId, long actorId, String runId,
                    String status, String error, String token, OpsStartOrigin origin) {
        Start view() { return new Start(sessionId, runId, status, error); }

        ChatSessionLinks.Operations operations() {
            return new ChatSessionLinks.Operations(planId, planVersion, actorId, incidentId, runId, origin);
        }

        DispatchProvenance.Incident incidentProof() {
            return new DispatchProvenance.Incident(planId, planVersion, incidentId, runId);
        }

        boolean configurationAllowed(PlanRow plan) {
            return incidentId == null && planId == plan.id() && actorId == plan.actorId()
                    && planVersion == plan.version() && origin.configurationAllowed(plan);
        }
    }

    record IncidentRow(long id, long planId, Long ruleId, long probeId, long bindingVersion, long actorId,
                       String status, String target, String agentId, Long generation, String observationAgentId,
                       Long observationGeneration, String sessionId, String previousSessionId, Evidence trigger,
                       Evidence latest, Evidence recovery, Trend trend, LocalDateTime startedAt, LocalDateTime updatedAt,
                       LocalDateTime recoveredAt, Long subscriptionId, Long subscriptionVersion, Long bindingRevision,
                       Long triggerId, Long triggerVersion, Long triggerEpisode, Long wakeVersion) {
        IncidentRow(long id, long planId, Long ruleId, long probeId, long bindingVersion, long actorId,
                    String status, String target, String agentId, Long generation, String observationAgentId,
                    Long observationGeneration, String sessionId, String previousSessionId, Evidence trigger,
                    Evidence latest, Evidence recovery, Trend trend, LocalDateTime startedAt, LocalDateTime updatedAt,
                    LocalDateTime recoveredAt) {
            this(id, planId, ruleId, probeId, bindingVersion, actorId, status, target, agentId, generation,
                    observationAgentId, observationGeneration, sessionId, previousSessionId, trigger, latest, recovery,
                    trend, startedAt, updatedAt, recoveredAt, null, null, null, null, null, null, null);
        }

        Incident view(Start start, List<RelatedEvidence> relatedEvidence, String repairStatus,
                      List<String> availableSessionIds, Progress progress) {
            return new Incident(id, planId, ruleId, probeId, status, target, agentId, agentId, generation,
                    observationAgentId, observationGeneration, sessionId, previousSessionId, start, trigger,
                    progress == null ? latest : progress.sample(), recovery, trend, startedAt, updatedAt, recoveredAt,
                    relatedEvidence, repairStatus,
                    subscriptionId, subscriptionVersion, bindingRevision, triggerId, triggerVersion, triggerEpisode, wakeVersion,
                    availableSessionIds, progress == null ? null : progress.summary());
        }
    }

    PlanRow plan(long id, boolean lock) {
        return findPlan(id, lock)
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND"));
    }

    Optional<PlanRow> findPlan(long id, boolean lock) {
        return optional("SELECT * FROM ai_ops_plan WHERE id=?" + (lock ? " FOR UPDATE" : ""), this::plan, id);
    }

    /** Reserve before inserting a plan. Concurrent requests wait for the winning transaction's receipt. */
    Long claimPlanSubmission(long actor, String keyDigest, String requestDigest) {
        jdbc.update("""
                INSERT INTO ai_ops_plan_submission(actor_id,key_digest,request_digest) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE key_digest=key_digest
                """, actor, keyDigest, requestDigest);
        return jdbc.queryForObject("""
                SELECT request_digest,plan_id FROM ai_ops_plan_submission
                WHERE actor_id=? AND key_digest=? FOR UPDATE
                """, (rs, n) -> {
            if (!requestDigest.equals(rs.getString(1))) throw new BusinessException(409, "AI_OPS_IDEMPOTENCY_CONFLICT");
            return rs.getObject(2, Long.class);
        }, actor, keyDigest);
    }

    void completePlanSubmission(PlanRow plan, String keyDigest, Start initial) {
        if (jdbc.update("""
                UPDATE ai_ops_plan_submission SET plan_id=?,submitted_version=?,configuration_session_id=?
                WHERE actor_id=? AND key_digest=? AND plan_id IS NULL
                """, plan.id(), plan.version(), initial == null ? null : initial.sessionId(), plan.actorId(), keyDigest) != 1) {
            throw new BusinessException(409, "AI_OPS_IDEMPOTENCY_CONFLICT");
        }
    }

    Optional<PlanRow> lockPlanForSend(long id) {
        return optional("SELECT * FROM ai_ops_plan WHERE id=? FOR UPDATE SKIP LOCKED", this::plan, id);
    }

    Optional<PlanRow> lockCollectorPlan(long id) {
        return OpsAdmissionBusy.nowait(() -> optional("SELECT * FROM ai_ops_plan WHERE id=? FOR UPDATE NOWAIT", this::plan, id));
    }

    record PlanSummary(PlanRow plan, long firing, Start configuration, boolean configurationCurrent,
                       Long submittedVersion, IncidentSummary latestIncident) {}

    // Resumes keep the original turn. Never follow a later user message in the same session.
    private static final String START_RUN = """
            COALESCE((SELECT a.run_id FROM ai_chat_run_attempt origin
                JOIN ai_chat_turn t ON t.id=origin.turn_id AND t.session_id=origin.session_id
                JOIN ai_chat_run_attempt a ON a.session_id=origin.session_id AND a.turn_id=origin.turn_id
                WHERE origin.session_id=s.session_id AND origin.run_id=s.run_id AND origin.attempt_no=1 AND t.user_id=s.actor_id
                ORDER BY a.attempt_no DESC LIMIT 1),s.run_id)
            """;

    private static final String SUMMARY = """
                SELECT p.*,s.session_id AS setup_session,s.status AS setup_status,s.error AS setup_error,
                       s.plan_version AS setup_version,s.trigger_kind,s.requested_by,s.wake_version AS setup_wake_version,
                       u.submitted_version,%s AS setup_run,
                       (SELECT COUNT(*) FROM ai_ops_incident i
                           WHERE i.plan_id=p.id AND i.actor_id=p.actor_id AND i.status='FIRING') AS firing_count
                FROM ai_ops_plan p
                LEFT JOIN ai_ops_plan_submission u ON u.plan_id=p.id AND u.actor_id=p.actor_id
                LEFT JOIN ai_ops_start s ON s.plan_id=p.id AND s.actor_id=p.actor_id AND s.incident_id IS NULL
                """.formatted(START_RUN);

    private static final String CURRENT_SUMMARY = SUMMARY + """
                AND s.start_order=(SELECT MAX(c.start_order) FROM ai_ops_start c
                                   WHERE c.plan_id=p.id AND c.incident_id IS NULL)
                WHERE p.deleted=FALSE
                """;

    List<PlanSummary> plans(long actor) {
        return jdbc.query(CURRENT_SUMMARY + " AND p.actor_id=? ORDER BY p.id DESC", (rs, n) -> summary(rs, n, null), actor);
    }

    Optional<PlanSummary> planSummary(long id) {
        return optional("SELECT base.*, " + INCIDENT_FIELDS + " FROM (" + CURRENT_SUMMARY + """
                AND p.id=?) base
                LEFT JOIN ai_ops_incident i ON i.id=(
                    SELECT recent.id FROM ai_ops_incident recent
                    WHERE recent.actor_id=base.actor_id AND recent.plan_id=base.id
                    ORDER BY recent.started_at DESC,recent.id DESC LIMIT 1
                )
                """ + INCIDENT_JOINS, (rs, n) -> summary(rs, n, incidentSummary(rs)), id);
    }

    Optional<PlanSummary> receipt(long actor, String keyDigest) {
        return optional(SUMMARY + """
                AND s.session_id=u.configuration_session_id AND s.plan_version=u.submitted_version
                AND s.trigger_kind='AUTO_CONFIGURE' AND s.requested_by=u.actor_id
                WHERE p.deleted=FALSE AND u.actor_id=? AND u.key_digest=?
                """, (rs, n) -> summary(rs, n, null), actor, keyDigest);
    }

    private PlanSummary summary(ResultSet rs, int n, IncidentSummary latestIncident) throws SQLException {
        var plan = plan(rs, n);
        String session = rs.getString("setup_session");
        Start setup = session == null ? null : new Start(session, rs.getString("setup_run"),
                rs.getString("setup_status"), rs.getString("setup_error"));
        boolean current = session != null && plan.enabled() && plan.version() == rs.getLong("setup_version")
                && OpsStartOrigin.read(rs, "setup_wake_version").configurationAllowed(plan);
        return new PlanSummary(plan, rs.getLong("firing_count"), setup, current,
                rs.getObject("submitted_version", Long.class), latestIncident);
    }

    private PlanRow plan(ResultSet rs, int n) throws SQLException {
        return new PlanRow(rs.getLong("id"), rs.getLong("actor_id"), rs.getLong("version"), rs.getBoolean("deleted"),
                rs.getString("reconciliation_error"), read(rs.getString("definition_json"), PlanInput.class),
                time(rs, "created_at"), time(rs, "updated_at"), rs.getBoolean("enabled"),
                rs.getBoolean("wake_enabled"), rs.getLong("wake_version"), rs.getLong("approval_revision"));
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

    List<RuleRow> enabledRules(long planId) {
        return jdbc.query("SELECT * FROM ai_ops_rule WHERE plan_id=? AND enabled=TRUE AND deleted=FALSE",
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

    Map<Long, List<Change>> ruleChanges(List<RuleRow> rules) {
        var changes = new HashMap<Long, List<Change>>();
        // Deleted rules are visible to the owner and do not count towards the active rule limit.
        for (int from = 0; from < rules.size(); from += 500) {
            var batch = rules.subList(from, Math.min(from + 500, rules.size()));
            jdbc.query("""
                    SELECT c.* FROM (
                        SELECT rule_id,version,ROW_NUMBER() OVER (PARTITION BY rule_id ORDER BY version DESC) AS pos
                        FROM ai_ops_rule_change WHERE rule_id IN (%s)
                    ) ranked JOIN ai_ops_rule_change c ON c.rule_id=ranked.rule_id AND c.version=ranked.version
                    WHERE ranked.pos<=100 ORDER BY c.rule_id,c.version DESC
                    """.formatted(placeholders(batch.size())), rs -> {
                changes.computeIfAbsent(rs.getLong("rule_id"), id -> new ArrayList<>()).add(change(rs, 0));
            }, batch.stream().map(RuleRow::id).toArray());
        }
        return changes;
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
                         String script, TrialSample sample, String probeAgent, LocalDateTime probeCreatedAt) {}

    List<InstanceState> ruleInstanceStates(PlanRow plan, Long ruleId) {
        return jdbc.query("""
                SELECT i.*,p.version AS probe_version,p.enabled AS probe_enabled,p.script_content,
                       p.target_agent_id AS probe_agent,p.created_at AS probe_created_at,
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
                            rs.getBoolean("probe_enabled"), rs.getString("script_content"), run,
                            rs.getString("probe_agent"), time(rs, "probe_created_at"));
                }, ruleId == null ? new Object[] {plan.actorId(), plan.id()}
                        : new Object[] {plan.actorId(), plan.id(), ruleId});
    }

    List<InstanceState> activeInstances(PlanRow plan) {
        return jdbc.query("""
                SELECT i.rule_id,i.agent_id,i.generation,i.probe_id,i.rule_version,i.status,
                       p.version AS probe_version,p.script_content,p.target_agent_id,p.created_at AS probe_created_at
                FROM ai_ops_rule_instance i
                JOIN ai_ops_rule r ON r.id=i.rule_id AND r.plan_id=i.plan_id AND r.probe_revision=i.rule_version
                JOIN monitor_probe p ON p.id=i.probe_id AND p.target_generation=i.generation
                WHERE i.plan_id=? AND i.status='ACTIVE' AND r.enabled=TRUE AND r.deleted=FALSE
                    AND p.created_by=? AND p.managed=TRUE AND p.kind='SHELL' AND p.enabled=TRUE AND p.retired_at IS NULL
                """, (rs, n) -> new InstanceState(rs.getLong("rule_id"), instance(rs, n), rs.getLong("probe_version"),
                true, rs.getString("script_content"), null, rs.getString("target_agent_id"), time(rs, "probe_created_at")),
                plan.id(), plan.actorId());
    }

    // A later failure does not erase the first measurement. Custom readings need not be trusted for repair.
    record PeriodicSample(String kind, String agent, LocalDateTime startedAt, String metrics) {}

    Map<Long, PeriodicSample> periodicSamples(PlanRow plan, Set<Long> probes) {
        if (probes.isEmpty()) return Map.of();
        var samples = new HashMap<Long, PeriodicSample>();
        // The wake cursor also advances on suppressed observations. A managed probe belongs to one plan;
        // after a scope change or an independent attachment, require evidence inside that scope.
        new NamedParameterJdbcTemplate(jdbc).query("""
                SELECT p.id,p.kind,r.dispatch_agent_id,r.started_at,r.result_json,
                    CASE WHEN r.id IS NULL OR r.id>s.after_run_id OR (p.managed=TRUE AND s.plan_version=1)
                        OR (r.started_at>:scopeSince AND (u.probe_id IS NULL OR r.started_at>u.attached_at))
                        THEN TRUE ELSE FALSE END AS scope_proven
                FROM monitor_probe p JOIN ai_ops_signal_state s ON s.probe_id=p.id
                LEFT JOIN ai_ops_network_reuse u ON u.plan_id=s.plan_id AND u.probe_id=p.id
                LEFT JOIN monitor_probe_run r ON r.id=(
                    SELECT m.id FROM monitor_probe_run m /*! FORCE INDEX (idx_monitor_run_probe_id) */
                    WHERE m.probe_id=p.id AND m.probe_version=p.version AND m.collection_revision=p.collection_revision
                        AND (m.id>s.after_run_id OR :wakeChanged)
                        AND m.run_intent='SCHEDULED' AND m.scheduled_for IS NOT NULL
                        AND m.reading_valid=TRUE AND m.finished_at>=m.started_at
                        AND ((p.kind='SHELL' AND m.status='HEALTHY' AND m.dispatch_state='SETTLED'
                            AND m.dispatch_actor_id=p.created_by AND m.dispatch_generation=p.target_generation
                            AND m.dispatch_agent_id=p.target_agent_id)
                        OR (p.kind IN ('HTTP','TCP','PING','BANDWIDTH') AND m.status IN ('HEALTHY','UNHEALTHY')
                            AND m.trusted=TRUE AND m.dispatch_state IS NULL AND m.dispatch_agent_id IS NULL
                            AND m.dispatch_generation IS NULL AND m.dispatch_actor_id IS NULL))
                    ORDER BY m.id DESC LIMIT 1)
                WHERE s.plan_id=:plan AND s.plan_version=:version AND p.id IN (:probes)
                """, Map.of("plan", plan.id(), "version", plan.version(), "probes", probes,
                "scopeSince", plan.updatedAt(), "wakeChanged", !plan.wakeEnabled() || plan.wakeVersion() > 1), rs -> {
            // The same cursor can represent reattachment or a wake pause. Ambiguous history is unknown.
            if (!rs.getBoolean("scope_proven")) return;
            samples.put(rs.getLong("id"), new PeriodicSample(rs.getString("kind"), rs.getString("dispatch_agent_id"),
                    time(rs, "started_at"), rs.getString("result_json")));
        });
        return samples;
    }

    boolean validReading(RuleInput definition, String metrics) {
        return validReading(AiOpsRuleReconciler.METRIC, AiOpsCollectors.unit(definition), metrics);
    }

    boolean validReading(String key, String unit, String metrics) {
        if (metrics == null) return false;
        try {
            return AiOpsCollectors.validReading(key, unit, json.readTree(metrics));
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

    List<NetworkRow> linkedNetwork(PlanRow plan, List<Long> probeIds) {
        if (probeIds.isEmpty()) return List.of();
        var args = new ArrayList<Long>();
        args.add(plan.id());
        args.add(plan.actorId());
        args.add(plan.version());
        args.add(plan.wakeVersion());
        args.addAll(probeIds);
        return jdbc.query("""
                SELECT n.* FROM ai_ops_network_probe n JOIN ai_ops_plan p ON p.id=n.plan_id
                WHERE p.id=? AND p.actor_id=? AND p.version=? AND p.wake_version=? AND p.deleted=FALSE
                  AND n.linked=TRUE AND n.probe_id IN (%s)
                """.formatted(placeholders(probeIds.size())), this::mapNetwork, args.toArray());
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

    /** A tool needs the original admission, not just a surviving start or incident row. */
    Optional<StartRow> admittedStart(String session, long actor, boolean sending) {
        String admission = """
                SELECT o.* FROM ai_ops_start o
                JOIN ai_chat_session s ON s.id=o.session_id AND s.user_id=o.actor_id
                JOIN ai_chat_run_snapshot r ON r.run_id=o.run_id AND r.session_id=s.id
                JOIN ai_chat_run_attempt a ON a.run_id=o.run_id AND a.session_id=s.id AND a.attempt_no=1
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=s.id AND t.user_id=o.actor_id
                WHERE o.session_id=? AND o.actor_id=?
                  AND s.archived_at IS NULL AND s.review_incident_ref IS NULL AND s.parent_session_id IS NULL
                  AND s.resource_agent_id IS NULL AND s.workspace_cluster_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM ai_ops_incident i WHERE i.session_id=s.id
                                  AND (o.incident_id IS NULL OR i.id<>o.incident_id))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=s.id AND x.run_order<r.run_order)
                  AND NOT EXISTS (SELECT 1 FROM host_security_scan h WHERE h.ai_session_id=s.id OR h.active_session_id=s.id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_scan_action d WHERE d.investigation_session_id=s.id)
                """;
        // A streaming snapshot write must not look like a missing or revoked admission.
        var row = sending ? OpsAdmissionBusy.nowait(() -> optional(admission + " FOR UPDATE NOWAIT", this::mapStart, session, actor))
                : optional(admission, this::mapStart, session, actor);
        return row.filter(start -> session.equals(start.sessionId()) && start.origin().validFor(actor, start.incidentId()));
    }

    Optional<Start> startView(String session) {
        return optional("""
                SELECT s.session_id,%s AS current_run,s.status,s.error FROM ai_ops_start s WHERE s.session_id=?
                """.formatted(START_RUN), (rs, n) -> startView(rs), session);
    }

    private Start startView(ResultSet rs) throws SQLException {
        return new Start(rs.getString("session_id"), rs.getString("current_run"),
                rs.getString("status"), rs.getString("error"));
    }

    Map<Long, Start> incidentStarts(List<IncidentRow> incidents) {
        if (incidents.isEmpty()) return Map.of();
        var starts = new HashMap<Long, Start>();
        jdbc.query("""
                SELECT s.incident_id,s.session_id,%s AS current_run,s.status,s.error
                FROM ai_ops_start s JOIN ai_ops_incident i ON i.id=s.incident_id AND i.session_id=s.session_id
                    AND i.actor_id=s.actor_id AND i.plan_id=s.plan_id
                WHERE s.session_id IN (%s)
                """.formatted(START_RUN, placeholders(incidents.size())), rs -> {
            starts.put(rs.getLong("incident_id"), startView(rs));
        }, incidents.stream().map(IncidentRow::sessionId).toArray());
        return starts;
    }

    Optional<StartRow> latestConfiguration(long planId) {
        return optional("""
                SELECT * FROM ai_ops_start WHERE plan_id=? AND incident_id IS NULL
                ORDER BY start_order DESC LIMIT 1
                """, this::mapStart, planId);
    }

    String queue(PlanRow plan, Long incidentId, String sessionId, OpsStartOrigin origin) {
        if (!origin.validFor(plan.actorId(), incidentId)) throw new IllegalArgumentException("Invalid operations launch");
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status,
                                         trigger_kind,requested_by,wake_version)
                VALUES(?,?,?,?,?,'PENDING',?,?,?)
                """, sessionId, plan.id(), plan.version(), incidentId, plan.actorId(),
                origin.kind().name(), origin.requestedBy(), origin.wakeVersion());
        return sessionId;
    }

    /** A fresh breach may reuse a cancelled claim, but never a session which reached chat admission. */
    boolean rearm(IncidentRow incident, PlanRow plan) {
        return jdbc.update("""
                UPDATE ai_ops_start SET status='PENDING',plan_version=?,claim_token=NULL,lease_until=NULL,error=NULL,
                    trigger_kind='INCIDENT',requested_by=NULL,wake_version=NULL
                WHERE session_id=? AND incident_id=? AND plan_id=? AND actor_id=? AND run_id IS NULL
                  AND (status='CANCELLED' OR status='PENDING' AND (plan_version<>? OR ?))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot r WHERE r.session_id=ai_ops_start.session_id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt a WHERE a.session_id=ai_ops_start.session_id)
                """, plan.version(), incident.sessionId(), incident.id(), plan.id(), plan.actorId(), plan.version(),
                !java.util.Objects.equals(incident.wakeVersion(), plan.wakeVersion())) == 1;
    }

    /** The command holds the source lock. A claimed start must be resolved by its own token holder. */
    void fenceMonitorStarts(long probeId, Long triggerId, Long subscriptionId, Long planId) {
        var rows = jdbc.query("""
                SELECT i.id FROM ai_ops_incident i
                JOIN ai_ops_start a ON a.incident_id=i.id AND a.session_id=i.session_id
                WHERE i.probe_id=? AND i.status='FIRING' AND a.status='PENDING' AND a.run_id IS NULL
                  AND (? IS NULL OR i.trigger_id=?) AND (? IS NULL OR i.subscription_id=?)
                  AND (? IS NULL OR i.plan_id=?) ORDER BY i.id
                """, (rs, n) -> rs.getLong(1), probeId, triggerId, triggerId, subscriptionId, subscriptionId, planId, planId);
        for (long id : rows) {
            var incident = incident(id, true).orElseThrow();
            cancelUnadmitted(incident, null);
        }
        jdbc.update("""
                UPDATE monitor_delivery SET status='SKIPPED',error='WAKE_PAUSED'
                WHERE status='PENDING' AND edge='FIRING' AND EXISTS (
                    SELECT 1 FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                    WHERE s.id=monitor_delivery.subscription_id AND s.binding_revision=monitor_delivery.binding_revision
                      AND t.probe_id=? AND (? IS NULL OR t.id=?) AND (? IS NULL OR s.id=?) AND (? IS NULL OR s.plan_id=?))
                """, probeId, triggerId, triggerId, subscriptionId, subscriptionId, planId, planId);
    }

    boolean cancelUnadmitted(IncidentRow incident, String token) {
        int cancelled = jdbc.update("""
                UPDATE ai_ops_start SET status='CANCELLED',claim_token=NULL,lease_until=NULL,error='AI_OPS_SCOPE_UNAVAILABLE'
                WHERE session_id=? AND incident_id=? AND run_id IS NULL
                  AND ((status='PENDING' AND ? IS NULL)
                       OR (status='STARTING' AND claim_token=? AND lease_until>CURRENT_TIMESTAMP(6)))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot r WHERE r.session_id=ai_ops_start.session_id)
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt a WHERE a.session_id=ai_ops_start.session_id)
                """, incident.sessionId(), incident.id(), token, token);
        if (cancelled == 1 && incident.subscriptionId() != null && "FIRING".equals(incident.status())) {
            jdbc.update("""
                    UPDATE monitor_delivery SET status='SKIPPED',error='AI_OPS_SCOPE_UNAVAILABLE'
                    WHERE subscription_id=? AND binding_revision=? AND episode=? AND edge='FIRING' AND status='DONE'
                    """, incident.subscriptionId(), incident.bindingRevision(), incident.triggerEpisode());
        }
        return cancelled == 1;
    }

    private StartRow mapStart(ResultSet rs, int n) throws SQLException {
        return new StartRow(rs.getString("session_id"), rs.getLong("plan_id"), rs.getLong("plan_version"),
                rs.getObject("incident_id", Long.class), rs.getLong("actor_id"), rs.getString("run_id"),
                rs.getString("status"), rs.getString("error"), rs.getString("claim_token"),
                OpsStartOrigin.read(rs, "wake_version"));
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

    Optional<IncidentRow> lockIncidentForSend(long id) {
        return optional("SELECT * FROM ai_ops_incident WHERE id=? FOR UPDATE SKIP LOCKED", this::mapIncident, id);
    }

    record IncidentListRow(IncidentRow incident, String repairStatus) {}

    private static final String LATEST_REPAIR = """
                LEFT JOIN ai_ops_repair_attempt a ON a.id=(
                    SELECT MAX(attempt.id) FROM ai_ops_repair_attempt attempt WHERE attempt.incident_id=i.id
                        AND attempt.actor_id=i.actor_id AND attempt.plan_id=i.plan_id AND attempt.session_id=i.session_id
                )
                """;

    private static final String INCIDENT_FIELDS = """
                i.id AS incident_id,i.plan_id AS incident_plan,i.status AS incident_status,i.started_at,i.subscription_id,
                COALESCE(signal_state.latest_json,i.latest_json) AS latest_json,
                COALESCE(c.id,review.id) AS chat_id,s.status AS investigation_status,a.state AS repair_status,a.receipt_at,
                CASE WHEN f.state='ADMITTED' AND ft.status='COMPLETED' AND (c.id IS NOT NULL OR review.id IS NOT NULL)
                          AND COALESCE(CHAR_LENGTH(reply.content),0)=0 THEN 'NO_REPORT'
                     WHEN f.state='ADMITTED' THEN COALESCE(ft.status,'UNKNOWN') ELSE f.state END AS follow_up_status,
                (s.run_id<>'' AND c.id IS NULL AND review.id IS NULL) AS session_deleted
                """;
    private static final String INCIDENT_JOINS = """
                LEFT JOIN ai_ops_start s ON s.incident_id=i.id AND s.session_id=i.session_id
                    AND s.plan_id=i.plan_id AND s.actor_id=i.actor_id
                LEFT JOIN ai_chat_session c ON c.id=s.session_id AND c.user_id=s.actor_id AND s.run_id<>''
                """ + LATEST_REPAIR + """
                LEFT JOIN ai_ops_follow_up f ON f.incident_id=i.id AND f.attempt_id=a.id
                LEFT JOIN ai_chat_run_attempt fa ON fa.run_id=f.run_id AND fa.session_id=f.session_id AND fa.attempt_no=1
                LEFT JOIN ai_chat_turn ft ON ft.id=fa.turn_id AND ft.session_id=f.session_id AND ft.user_id=i.actor_id
                LEFT JOIN ai_chat_message reply ON reply.id=fa.assistant_message_id AND reply.session_id=f.session_id
                    AND reply.role='assistant'
                LEFT JOIN ai_chat_session review ON review.id=ft.session_id AND review.user_id=i.actor_id
                    AND review.review_incident_ref=CONCAT('ops:',i.id) AND review.parent_session_id IS NULL
                LEFT JOIN ai_ops_signal_state signal_state ON i.status='FIRING' AND i.subscription_id IS NULL
                    AND signal_state.plan_id=i.plan_id AND signal_state.probe_id=i.probe_id AND signal_state.incident_id=i.id
                """;

    IncidentSummary incidentSummary(long actor, long planId, long incidentId) {
        return incidentProgress(actor, planId, incidentId).map(Progress::summary).orElse(null);
    }

    record Progress(IncidentSummary summary, Evidence sample) {}

    Optional<Progress> incidentProgress(long actor, long planId, long incidentId) {
        return optional("SELECT " + INCIDENT_FIELDS + " FROM ai_ops_incident i " + INCIDENT_JOINS
                + " WHERE i.actor_id=? AND i.plan_id=? AND i.id=?", (rs, n) -> progress(rs), actor, planId, incidentId);
    }

    /** A reserved or deleted transcript is not a usable chat link. Keep its incident and repair visible. */
    private IncidentSummary incidentSummary(ResultSet rs) throws SQLException {
        var result = progress(rs);
        return result == null ? null : result.summary();
    }

    private Progress progress(ResultSet rs) throws SQLException {
        var id = rs.getObject("incident_id", Long.class);
        if (id == null) return null;
        var sample = read(rs.getString("latest_json"), Evidence.class);
        long planId = rs.getLong("incident_plan");
        String status = rs.getString("incident_status");
        if ("FIRING".equals(status) && rs.getObject("subscription_id") != null) {
            sample = incident(id).filter(row -> row.planId() == planId).flatMap(this::latest).orElse(sample);
        }
        var repair = rs.getString("repair_status");
        var receipt = time(rs, "receipt_at");
        var summary = new IncidentSummary(id, planId, rs.getString("chat_id"), time(rs, "started_at"),
                status, rs.getString("investigation_status"), repair,
                "VERIFYING".equals(repair) && receipt != null ? AiOpsRepairResults.verificationDeadline(receipt) : null,
                sample.observedAt(), sample.value(), sample.unit(), sample.comparator(), sample.threshold(),
                rs.getString("follow_up_status"), rs.getBoolean("session_deleted"));
        return new Progress(summary, sample);
    }

    Optional<Long> followUpIncident(String session, long actor) {
        return optional("""
                SELECT i.id FROM ai_ops_follow_up f JOIN ai_ops_incident i ON i.id=f.incident_id
                JOIN ai_chat_session c ON c.id=f.session_id AND c.user_id=i.actor_id
                WHERE f.session_id=? AND i.actor_id=? AND f.state='ADMITTED'
                  AND c.review_incident_ref=CONCAT('ops:',i.id) AND c.parent_session_id IS NULL
                """, (rs, n) -> rs.getLong(1), session, actor);
    }

    private static String incidentScope(Long viewer, Long planId, String hostId, String repairStatus, List<Object> args) {
        StringBuilder sql = new StringBuilder(" WHERE 1=1");
        if (viewer != null) {
            sql.append(" AND i.actor_id=?");
            args.add(viewer);
        }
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

    private static final String INCIDENT_PLAN = " LEFT JOIN ai_ops_plan p ON p.id=i.plan_id AND p.actor_id=i.actor_id AND p.deleted=FALSE ";

    Map<String, Long> incidentCounts(Long viewer, Long planId, String hostId, String repairStatus, ListQuery grid) {
        var args = new java.util.ArrayList<>();
        String sql = "SELECT i.status, COUNT(*) FROM ai_ops_incident i "
                + (grid.where().isEmpty() ? "" : INCIDENT_PLAN)
                + (grid.where().isEmpty() && (repairStatus == null || repairStatus.isBlank()) ? "" : LATEST_REPAIR)
                + incidentScope(viewer, planId, hostId, repairStatus, args) + grid.positional(args) + " GROUP BY i.status";
        Map<String, Long> result = new java.util.HashMap<>();
        jdbc.query(sql, rs -> { result.put(rs.getString(1), rs.getLong(2)); }, args.toArray());
        return result;
    }

    List<IncidentListRow> incidents(Long viewer, Long planId, String hostId, String repairStatus, String eventStatus, int limit, long offset, ListQuery grid) {
        var args = new java.util.ArrayList<>();
        String sql = "SELECT i.*, a.state AS repair_status FROM ai_ops_incident i " + LATEST_REPAIR
                + (grid.equals(ListQuery.EMPTY) ? "" : INCIDENT_PLAN)
                + incidentScope(viewer, planId, hostId, repairStatus, args) + grid.positional(args);
        if (eventStatus != null) {
            sql += " AND i.status=?";
            args.add(eventStatus);
        }
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql + " ORDER BY " + grid.order() + "i.id DESC LIMIT ? OFFSET ?", (rs, n) -> new IncidentListRow(mapIncident(rs, n),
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
                time(rs, "started_at"), time(rs, "updated_at"), time(rs, "recovered_at"),
                rs.getObject("subscription_id", Long.class), rs.getObject("subscription_version", Long.class),
                rs.getObject("binding_revision", Long.class), rs.getObject("trigger_id", Long.class),
                rs.getObject("trigger_version", Long.class), rs.getObject("trigger_episode", Long.class),
                rs.getObject("wake_version", Long.class));
    }

    Optional<Evidence> latest(IncidentRow incident) {
        if (!"FIRING".equals(incident.status())) return Optional.of(incident.latest());
        if (incident.subscriptionId() != null) return subscriptionLatest(incident);
        return optional("""
                SELECT latest_json FROM ai_ops_signal_state
                WHERE plan_id=? AND probe_id=? AND incident_id=?
                """, (rs, n) -> read(rs.getString(1), Evidence.class),
                incident.planId(), incident.probeId(), incident.id());
    }

    // Only a processed reading inside this still-open episode can supersede its frozen evidence.
    private Optional<Evidence> subscriptionLatest(IncidentRow incident) {
        Evidence trigger = incident.trigger();
        return optional("""
                SELECT r.id,r.probe_version,r.finished_at,m.value_double,m.metric_key,m.unit,
                       t.measure_after AS trigger_measure_after,s.measure_after AS subscription_measure_after,
                       CASE WHEN p.kind IN ('HEARTBEAT','CLUSTER') THEN r.result_json END AS result_json,
                       t.member_state_json
                FROM monitor_subscription s JOIN monitor_trigger t ON t.id=s.trigger_id
                JOIN monitor_probe p ON p.id=t.probe_id AND p.collection_revision=t.collection_revision
                JOIN ai_ops_plan a ON a.id=s.plan_id AND a.actor_id=p.created_by
                JOIN monitor_probe_run r ON r.probe_id=p.id AND r.collection_revision=t.collection_revision
                JOIN monitor_metric_point m ON m.run_id=r.id AND m.probe_id=r.probe_id
                WHERE s.id=? AND s.incident_id=? AND s.binding_revision=? AND s.plan_id=?
                  AND t.id=? AND t.episode=? AND t.firing=TRUE AND t.probe_id=? AND t.collection_revision=?
                  AND t.owner_id=? AND p.created_by=t.owner_id AND s.retired=FALSE AND t.retired=FALSE
                  AND s.version=? AND a.wake_version=? AND a.wake_enabled=TRUE AND a.enabled=TRUE AND a.deleted=FALSE
                  AND p.trigger_mode<>'SHADOW' AND (p.kind<>'SHELL' OR p.consume_shell_version=t.collection_revision)
                  AND s.enabled=TRUE AND t.enabled=TRUE AND p.enabled=TRUE AND p.retired_at IS NULL
                  AND r.id>? AND r.id<=t.last_run_id AND r.reading_valid=TRUE AND r.evaluation_state='DONE'
                  AND (t.window_seconds IS NULL OR r.id=t.window_run_id)
                  AND r.id>GREATEST(s.after_run_id,t.after_run_id,p.trigger_cutover_run_id)
                  AND (r.status='HEALTHY' OR (r.status='UNHEALTHY' AND p.kind IN ('HTTP','TCP','PING','BANDWIDTH')))
                  AND r.finished_at IS NOT NULL AND m.metric_key=? AND m.value_double IS NOT NULL
                  AND s.authorized_metric=m.metric_key AND t.metric=m.metric_key AND COALESCE(m.unit,'')=COALESCE(t.unit,'')
                ORDER BY r.id DESC LIMIT 1
                """, (rs, n) -> trigger.passive() != null ? MonitorPassiveWindow.latest(this, incident.latest(), rs)
                : new Evidence(trigger.probeId(), rs.getLong(2), rs.getLong(1), trigger.kind(),
                trigger.target(), trigger.observationAgentId(), trigger.observationGeneration(), time(rs, "finished_at"),
                rs.getString(5), rs.getDouble(4), rs.getString(6), trigger.comparator(), trigger.threshold()),
                incident.subscriptionId(), incident.id(), incident.bindingRevision(), incident.planId(), incident.triggerId(),
                incident.triggerEpisode(), incident.probeId(), incident.bindingVersion(), incident.actorId(),
                incident.subscriptionVersion(), incident.wakeVersion(), incident.latest().runId(), trigger.metric())
                .filter(value -> trigger.metric().equals(value.metric()) && Double.isFinite(value.value())
                        && java.util.Objects.toString(trigger.unit(), "").equals(java.util.Objects.toString(value.unit(), "")));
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
                WHERE plan_id=? AND probe_id=? AND subscription_id IS NULL AND status='FIRING'
                """, planId, probeId);
    }

    void retireHost(long planId, String agentId, long generation) {
        jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=? AND agent_id=? AND generation=? AND subscription_id IS NULL AND status='FIRING'
                """, planId, agentId, generation);
    }

    void retireManaged(long planId, long probeId) {
        jdbc.update("""
                UPDATE ai_ops_incident SET status='RETIRED',updated_at=CURRENT_TIMESTAMP(6)
                WHERE plan_id=? AND probe_id=? AND subscription_id IS NULL AND status='FIRING'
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

    static String placeholders(int size) {
        return String.join(",", Collections.nCopies(size, "?"));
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
