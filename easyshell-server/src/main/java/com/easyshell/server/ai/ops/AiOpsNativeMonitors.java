package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorProbeService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsPlans.*;
import static com.easyshell.server.ai.ops.AiOpsStore.*;

@Service
@RequiredArgsConstructor
class AiOpsNativeMonitors {
    private static final int MAX_MONITORS = 20;
    static final Map<String, Map<String, String>> METRICS = Map.of(
            "HTTP", Map.of("status_code", "code", "response_ms", "ms", "body_bytes", "bytes"),
            "TCP", Map.of("success_percent", "%", "connect_ms_avg", "ms", "connect_ms_max", "ms"),
            "PING", Map.of("packet_loss_percent", "%", "rtt_min_ms", "ms", "rtt_avg_ms", "ms", "rtt_max_ms", "ms"),
            "BANDWIDTH", Map.of("mbps", "Mbps", "bytes", "bytes", "duration_ms", "ms", "success_percent", "%"));
    private static final Set<String> MEASURED = Set.of("HEALTHY", "UNHEALTHY");
    private final AiOpsStore store;
    private final AiOpsSessionAccess sessions;
    private final AiOpsTargets targets;
    private final AiOpsIncidentContext incidents;
    private final AiOpsNativeMonitorAccess nativeAccess;
    private final ObjectProvider<MonitorProbeService> monitors;
    private final TransactionTemplate transactions;
    private final MonitorSourceDecisions sources;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<PlanMonitor> list(long planId, AiToolContext context) {
        var scope = scope(planId, context, false);
        return projection(scope, false).stream().map(row -> row.monitor().withTriggerEligibility(
                triggerEligible(row.monitor(), row.current() && row.signalCurrent()))).toList();
    }

    private record Listed(PlanMonitor monitor, NetworkRow link, boolean current, boolean signalCurrent,
                          LocalDateTime memberSince) {}

    private List<Listed> projection(NativeScope scope, boolean collection) {
        var plan = scope.plan();
        // The owner receipt has already checked the account. Pausing AI wakeups does not stop sampling.
        boolean eligiblePlan = collection ? plan.enabled() : incidents.eligiblePlan(plan);
        var listed = store.jdbc.query("""
                SELECT n.*,p.version,p.name,p.kind,p.target,p.enabled,p.interval_seconds,p.alert_json,p.config_json,
                    p.trigger_mode,p.target_agent_id,p.target_generation,m.desired_enabled,
                    m.endpoint AS owned_endpoint,r.endpoint AS reused_endpoint,s.plan_version AS signal_plan_version,
                    CASE WHEN p.managed=TRUE AND p.version=m.probe_version AND u.id IS NOT NULL
                        AND p.target_agent_id IS NULL AND p.target_generation IS NULL
                        AND n.agent_id IS NULL AND n.generation IS NULL THEN TRUE ELSE FALSE END AS owned_current
                FROM ai_ops_network_probe n JOIN monitor_probe p ON p.id=n.probe_id
                JOIN ai_ops_plan plan ON plan.id=n.plan_id AND plan.version=? AND plan.actor_id=p.created_by
                    AND plan.deleted=FALSE AND plan.wake_version=?
                LEFT JOIN ai_ops_native_monitor m ON m.probe_id=p.id AND m.plan_id=n.plan_id AND m.retired=FALSE
                LEFT JOIN sys_user u ON u.id=p.created_by AND u.status=1
                LEFT JOIN ai_ops_network_reuse r ON r.plan_id=n.plan_id AND r.probe_id=p.id
                LEFT JOIN ai_ops_signal_state s ON s.plan_id=n.plan_id AND s.probe_id=p.id
                WHERE n.plan_id=? AND p.created_by=? AND n.linked=TRUE AND p.retired_at IS NULL
                    AND ((p.managed=TRUE AND m.probe_id IS NOT NULL) OR p.managed=FALSE)
                    AND (r.probe_id IS NULL OR r.probe_version=p.version)
                ORDER BY p.id
                """, (rs, n) -> {
            String endpoint = rs.getString("owned_endpoint");
            boolean owned = endpoint != null;
            String reused = rs.getString("reused_endpoint");
            long id = rs.getLong("probe_id");
            if (reused != null && !plan.networkTargets().contains(reused)) return null;
            if (scope.context() != null && !owned) return null;
            var monitor = new PlanMonitor(id, rs.getString("name"), rs.getString("kind"),
                    owned ? endpoint : reused != null ? reused : rs.getString("target"),
                    rs.getBoolean("enabled") && (!(owned || reused != null) || plan.enabled()), owned,
                    rs.getInt("interval_seconds"), rs.getString("alert_json"), rs.getString("config_json"), null);
            if (scope.context() != null && !scope.allows(id, monitor.target())) {
                return null;
            }
            if (collection && ("ACTIVE".equals(rs.getString("trigger_mode")) || rs.getObject("target_agent_id") != null
                    || rs.getObject("target_generation") != null || owned && !rs.getBoolean("desired_enabled")
                    || !owned && reused == null && (plan.definition().probeIds() == null
                        || !plan.definition().probeIds().contains(id)))) return null;
            boolean currentBinding = eligiblePlan && monitor.enabled()
                    && (!owned || rs.getBoolean("owned_current") && nativeAccess.matchesEndpoint(
                            plan, endpoint, monitor.kind(), rs.getString("target"), monitor.configJson()));
            return new Listed(monitor, store.mapNetwork(rs, n), currentBinding,
                    Objects.equals(rs.getObject("signal_plan_version", Long.class), plan.version()), null);
        }, plan.version(), plan.wakeVersion(), plan.id(), plan.actorId()).stream().filter(Objects::nonNull).toList();
        var hosts = listed.stream().filter(Listed::current).map(row -> row.link().agentId())
                .filter(Objects::nonNull).distinct().toList();
        if (hosts.isEmpty()) return listed;
        var linked = targets.linkedHosts(plan, hosts);
        return listed.stream().map(row -> {
            var link = row.link();
            if (!row.current() || link.agentId() == null) return row;
            var host = linked.get(link.agentId());
            boolean current = host != null && Objects.equals(link.generation(), host.generation());
            return new Listed(row.monitor(), link, current, row.signalCurrent(), current ? host.memberSince() : null);
        }).toList();
    }

    Monitoring monitoring(PlanRow plan) {
        record ActiveMetric(String key, LocalDateTime memberSince) {}
        var active = new HashMap<Long, ActiveMetric>();
        for (var row : projection(new NativeScope(plan, null), true)) {
            if (!row.current()) continue;
            var monitor = row.monitor();
            if (!row.signalCurrent() || !METRICS.containsKey(monitor.kind())) return null;
            var condition = condition(monitor);
            if (condition == null || !METRICS.get(monitor.kind()).containsKey(condition.metric())) return null;
            active.put(monitor.probeId(), new ActiveMetric(condition.metric(), row.memberSince()));
        }
        var samples = store.periodicSamples(plan, active.keySet());
        if (samples.size() != active.size()) return null;
        long sampled = 0;
        for (var entry : samples.entrySet()) {
            var sample = entry.getValue();
            if (sample.startedAt() == null) continue;
            var metric = active.get(entry.getKey());
            if (metric.memberSince() != null && metric.memberSince().isAfter(sample.startedAt())) continue;
            if (sample.metrics() == null) return null;
            if (store.validReading(metric.key(), METRICS.get(sample.kind()).get(metric.key()), sample.metrics())) sampled++;
        }
        return new Monitoring(active.size(), sampled);
    }

    private AiOpsIncidentContext.TriggerCondition condition(PlanMonitor monitor) {
        return incidents.triggerCondition(monitor.kind(), monitor.alertJson(),
                () -> incidents.expectedHttpStatus(monitor.configJson()));
    }

    private Boolean triggerEligible(PlanMonitor monitor, boolean currentBinding) {
        var metrics = METRICS.get(monitor.kind());
        if (!currentBinding || metrics == null) return false;
        var condition = condition(monitor);
        // A legacy metric outside the known executor contract cannot be verified from the saved probe.
        return condition == null ? Boolean.FALSE : metrics.containsKey(condition.metric()) ? Boolean.TRUE : null;
    }

    public record ReusableMonitor(long probeId, long probeVersion, String name, String kind, String target,
                                  int intervalSeconds, String metric, String comparator, double threshold) {}

    List<ReusableMonitor> reusable(AiToolContext context) {
        var scope = configurationScope(context, false);
        return candidates(scope, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReusableMonitor reuse(AiToolContext context, long probeId, long probeVersion) {
        var scope = configurationScope(context, true);
        var plan = scope.plan();
        if (plan.definition().probeIds().contains(probeId)) throw outside();
        var candidate = candidates(scope, probeId).stream().filter(row -> row.probeVersion() == probeVersion)
                .findFirst().orElseThrow(AiOpsNativeMonitors::outside);
        var old = store.network(plan.id(), probeId).orElse(null);
        if (old != null && old.linked()) {
            if (old.agentId() != null || old.generation() != null) throw outside();
            if (store.optional("""
                    SELECT probe_version,endpoint FROM ai_ops_network_reuse WHERE plan_id=? AND probe_id=?
                    """, (rs, n) -> probeVersion == rs.getLong(1) && candidate.target().equals(rs.getString(2)),
                    plan.id(), probeId).orElse(false)) return candidate;
        }
        if (store.jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_ops_network_reuse r JOIN ai_ops_network_probe n
                ON n.plan_id=r.plan_id AND n.probe_id=r.probe_id WHERE r.plan_id=? AND n.linked=TRUE
                """, Integer.class, plan.id()) >= MAX_MONITORS) {
            throw new BusinessException(409, "AI_OPS_NATIVE_MONITOR_LIMIT");
        }
        store.initializeSignal(plan.id(), plan.version(), probeId);
        // The source mutex also orders run allocation. A late completion from before attachment is ineligible.
        store.jdbc.update("""
                UPDATE ai_ops_signal_state SET plan_version=?,after_run_id=GREATEST(after_run_id,COALESCE(last_run_id,0),?)
                WHERE plan_id=? AND probe_id=?
                """, plan.version(), new MonitorBindings(store).boundary(probeId), plan.id(), probeId);
        store.jdbc.update("""
                INSERT INTO ai_ops_network_reuse(plan_id,probe_id,probe_version,endpoint,source_session_id)
                VALUES(?,?,?,?,?)
                ON DUPLICATE KEY UPDATE probe_version=?,endpoint=?,source_session_id=?,attached_at=CURRENT_TIMESTAMP(6)
                """, plan.id(), probeId, probeVersion, candidate.target(), context.sessionId(),
                probeVersion, candidate.target(), context.sessionId());
        store.jdbc.update("""
                INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(?,?,1,TRUE)
                ON DUPLICATE KEY UPDATE linked=TRUE,link_version=link_version+1,agent_id=NULL,generation=NULL
                """, plan.id(), probeId);
        store.retire(plan.id(), probeId);
        return candidate;
    }

    private NativeScope configurationScope(AiToolContext context, boolean write) {
        if (context == null) throw outside();
        var scope = scope(0, context, write);
        if (!scope.context().configuration() || scope.context().bounded()) throw outside();
        return scope;
    }

    private List<ReusableMonitor> candidates(NativeScope scope, Long probeId) {
        var endpoints = scope.targets().stream().map(AiOpsNetworkEndpoint::parse).toList();
        var targets = endpoints.stream().map(AiOpsNetworkEndpoint::target).distinct().toList();
        var plan = scope.plan();
        var matcher = new MonitorSourceMatcher(store);
        var probes = probeId == null ? matcher.candidates(plan.actorId(), targets, null, 0, null, false)
                : matcher.lock(plan.actorId(), List.of(probeId));
        var excluded = new java.util.HashSet<>(plan.definition().probeIds());
        excluded.addAll(store.jdbc.queryForList("""
                SELECT t.probe_id FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                WHERE s.plan_id=? AND t.retired=FALSE AND s.retired=FALSE
                """, Long.class, plan.id()));
        return probes.stream().filter(p -> "LEGACY".equals(p.mode()) && !excluded.contains(p.id())).map(p -> {
            var endpoint = endpoints.stream().filter(e -> p.network(e, true)).findFirst().orElse(null);
            if (endpoint == null) return null;
            var condition = incidents.triggerCondition(p.kind(), p.alert(), () -> p.config().path("expectedStatus").asInt(0));
            if (condition == null || !METRICS.get(p.kind()).containsKey(condition.metric())) return null;
            return new ReusableMonitor(p.id(), p.version(), p.name(), p.kind(), endpoint.value(), p.interval(),
                    condition.metric(), condition.comparator(), condition.threshold());
        }).filter(Objects::nonNull).limit(100).toList();
    }

    NativeMonitor detail(long planId, long probeId, AiToolContext context) {
        var scope = scope(planId, context, false);
        NativeRow row = find(scope, probeId);
        return view(scope, row);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public NativeMonitor create(long planId, long actor, NativeMonitorInput input, AiToolContext context) {
        var scope = scope(planId, context, true);
        if (scope.draftProbeId() != null || actor != scope.plan().actorId() || context != null
                && (context.userId() != actor || planId != 0 && planId != scope.plan().id())) throw outside();
        var definition = normalize(scope, input, null);
        var owned = store.nativeMonitors(scope.plan().id());
        for (var existing : owned) {
            if (!existing.desiredEnabled() && !existing.monitor().enabled()
                    && existing.definition().equals(definition)) return view(scope, existing);
        }
        sources.guardNative(scope.plan(), scope.context(), definition);
        if (owned.size() >= MAX_MONITORS) {
            throw new BusinessException(409, "AI_OPS_NATIVE_MONITOR_LIMIT");
        }
        var probe = monitors.getObject().createManaged(scope.plan().actorId(), probeInput(definition, false));
        long id = probe.getId();
        store.jdbc.update("""
                INSERT INTO ai_ops_native_monitor(probe_id,plan_id,version,probe_version,endpoint,definition_json)
                VALUES(?,?,1,?,?,?)
                """, id, scope.plan().id(), probe.getVersion(), definition.target(), store.json(definition));
        store.jdbc.update("""
                INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(?,?,1,TRUE)
                """, scope.plan().id(), id);
        store.initializeSignal(scope.plan().id(), scope.plan().version(), id);
        change(scope.plan(), id, 1, probe.getVersion(), "CREATE", actor, context, definition.reason(), definition, null);
        return view(scope, find(scope, id));
    }

    @Transactional
    public NativeMonitor update(long planId, long probeId, long actor, NativeMonitorInput input, AiToolContext context) {
        var scope = scope(planId, context, true);
        var row = writable(scope, probeId);
        var definition = normalize(scope, input, row.definition());
        return save(scope, row, definition, false, "UPDATE", actor, context, definition.reason(), null);
    }

    @Transactional
    public NativeMonitor enabled(long planId, long probeId, long actor, EnableRule input, AiToolContext context) {
        if (input == null || input.enabled() == null) throw invalid("NATIVE_MONITOR_ENABLED_REQUIRED");
        var scope = scope(planId, context, true);
        var row = writable(scope, probeId);
        var probe = current(row);
        if (probe.isEnabled() == input.enabled()) return view(scope, row);
        String reason = reason(context, input.reason());
        MonitorSample sample = input.enabled() ? store.nativeSample(row) : null;
        if (input.enabled() && !trialPassed(row, sample)) {
            throw new BusinessException(409, "AI_OPS_NATIVE_MONITOR_TRIAL_REQUIRED");
        }
        return save(scope, row, row.definition(), input.enabled(), input.enabled() ? "ENABLE" : "PAUSE",
                actor, context, reason, sample);
    }

    @Transactional
    public void delete(long planId, long probeId, long actor, String reason, AiToolContext context) {
        var scope = scope(planId, context, true);
        if (scope.draftProbeId() != null) throw outside();
        retire(scope.plan(), writable(scope, probeId), actor, context, reason(context, reason));
    }

    @Transactional
    public NativeMonitor lock(long planId, long probeId, long actor, LockRule input) {
        if (input == null || input.locked() == null) throw invalid("NATIVE_MONITOR_LOCK_REQUIRED");
        var plan = store.plan(planId, true);
        if (plan.deleted()) throw new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND");
        var scope = new NativeScope(plan, null);
        var row = find(scope, probeId);
        if (row.retired()) throw notFound();
        if (row.locked() == input.locked()) return view(scope, row);
        store.jdbc.update("UPDATE ai_ops_native_monitor SET locked=?,version=version+1 WHERE probe_id=?",
                input.locked(), probeId);
        change(plan, probeId, row.version() + 1, row.probeVersion(), input.locked() ? "LOCK" : "UNLOCK", actor,
                null, null, row.definition(), null);
        return view(scope, find(scope, probeId));
    }

    NativeTrial run(long planId, long probeId, AiToolContext context) {
        NativeRow trial = transactions.execute(tx -> {
            var scope = scope(planId, context, true);
            var row = writable(scope, probeId);
            if (current(row).isEnabled()) throw new BusinessException(409, "AI_OPS_NATIVE_MONITOR_PAUSE_FOR_TRIAL");
            if (row.trialAfterRunId() == null) {
                long previous = store.jdbc.queryForObject("""
                        SELECT COALESCE(MAX(id),0) FROM monitor_probe_run WHERE probe_id=?
                        """, Long.class, probeId);
                store.jdbc.update("UPDATE ai_ops_native_monitor SET trial_after_run_id=? WHERE probe_id=?",
                        previous, probeId);
            }
            return row;
        });
        monitors.getObject().runNow(probeId, trial.probeVersion());
        return new NativeTrial(probeId, trial.probeVersion(), "QUEUED");
    }

    void reconcile(PlanRow plan) {
        boolean active = plan.enabled() && targets.actorActive(plan.actorId());
        for (NativeRow row : store.nativeMonitors(plan.id())) {
            if (plan.deleted() || !plan.networkTargets().contains(row.endpoint())) {
                retire(plan, row, plan.actorId(), null, plan.deleted() ? "PLAN_DELETED" : "ENDPOINT_REMOVED");
                continue;
            }
            boolean scheduled = active && row.desiredEnabled();
            if (row.monitor().enabled() != scheduled) {
                String action = scheduled ? "RESUME" : "SUSPEND";
                updateProbe(plan, row, row.definition(), scheduled, row.desiredEnabled(), action,
                        plan.actorId(), null, null, null);
            }
            if (!active) store.retire(plan.id(), row.probeId());
        }
        record Reused(long probeId, String endpoint, boolean current) {}
        for (var row : store.jdbc.query("""
                SELECT r.probe_id,r.endpoint,
                   CASE WHEN p.version=r.probe_version AND p.retired_at IS NULL AND p.enabled=TRUE
                        AND p.managed=FALSE AND p.created_by=? THEN TRUE ELSE FALSE END AS current_probe
                FROM ai_ops_network_reuse r JOIN ai_ops_network_probe n ON n.plan_id=r.plan_id AND n.probe_id=r.probe_id
                LEFT JOIN monitor_probe p ON p.id=r.probe_id
                WHERE r.plan_id=? AND n.linked=TRUE ORDER BY r.probe_id
                """, (rs, n) -> new Reused(rs.getLong(1), rs.getString(2), rs.getBoolean(3)), plan.actorId(), plan.id())) {
            if (plan.deleted() || !row.current() || !plan.networkTargets().contains(row.endpoint())) {
                store.initializeSignal(plan.id(), plan.version(), row.probeId());
                store.jdbc.update("""
                        UPDATE ai_ops_network_probe SET linked=FALSE,link_version=link_version+1 WHERE plan_id=? AND probe_id=?
                        """, plan.id(), row.probeId());
                store.retire(plan.id(), row.probeId());
            }
        }
    }

    private NativeMonitor save(NativeScope scope, NativeRow row, NativeMonitorInput definition, boolean enabled,
                               String action, long actor, AiToolContext context, String reason, MonitorSample sample) {
        updateProbe(scope.plan(), row, definition, enabled, enabled, action, actor, context, reason, sample);
        return view(scope, find(scope, row.probeId()));
    }

    private void updateProbe(PlanRow plan, NativeRow row, NativeMonitorInput definition, boolean enabled,
                             boolean desiredEnabled, String action, long actor, AiToolContext context,
                             String reason, MonitorSample sample) {
        var probe = monitors.getObject().updateManaged(row.probeId(), probeInput(definition, enabled));
        if (probe.getVersion() == row.probeVersion()) {
            throw new IllegalStateException("Native monitor update did not create a new revision");
        }
        store.jdbc.update("""
                UPDATE ai_ops_native_monitor SET version=version+1,probe_version=?,endpoint=?,definition_json=?,
                    desired_enabled=?,trial_after_run_id=NULL WHERE probe_id=?
                """, probe.getVersion(), definition.target(), store.json(definition), desiredEnabled, row.probeId());
        change(plan, row.probeId(), row.version() + 1, probe.getVersion(), action, actor, context, reason, definition, sample);
        store.retire(plan.id(), row.probeId());
    }

    private void retire(PlanRow plan, NativeRow row, long actor, AiToolContext context, String reason) {
        monitors.getObject().retireManaged(row.probeId());
        store.jdbc.update("""
                UPDATE ai_ops_native_monitor SET version=version+1,retired=TRUE,desired_enabled=FALSE,
                    trial_after_run_id=NULL WHERE probe_id=?
                """, row.probeId());
        store.jdbc.update("""
                UPDATE ai_ops_network_probe SET linked=FALSE,link_version=link_version+1 WHERE plan_id=? AND probe_id=?
                """, plan.id(), row.probeId());
        store.retire(plan.id(), row.probeId());
        change(plan, row.probeId(), row.version() + 1, row.probeVersion(), "RETIRE", actor, context, reason,
                row.definition(), null);
    }

    private void change(PlanRow plan, long probeId, long version, long probeVersion, String action, long actor,
                        AiToolContext context, String reason, NativeMonitorInput definition, MonitorSample trial) {
        store.jdbc.update("""
                INSERT INTO ai_ops_native_monitor_change(probe_id,version,probe_version,plan_version,action,actor_id,source_session_id,
                    reason,definition_json,trial_json) VALUES (?,?,?,?,?,?,?,?,?,?)
                """, probeId, version, probeVersion, plan.version(), action, actor, context == null ? null : context.sessionId(),
                reason, store.json(definition), store.json(trial));
    }

    private NativeMonitor view(NativeScope scope, NativeRow row) {
        MonitorSample sample = store.nativeSample(row);
        var changes = store.nativeChanges(row.probeId()).stream()
                .filter(change -> scope.context() == null || scope.context().networkTargets().contains(change.definition().target()))
                .toList();
        var plan = scope.plan();
        var monitor = row.monitor();
        boolean currentBinding = monitor.enabled() && !row.retired() && incidents.eligiblePlan(plan)
                && incidents.networkBinding(plan, row.probeId(), row.probeVersion()).isPresent()
                && store.optional("SELECT plan_version FROM ai_ops_signal_state WHERE plan_id=? AND probe_id=?",
                        (rs, n) -> rs.getLong(1) == plan.version(), plan.id(), row.probeId()).orElse(false);
        var eligibility = triggerEligible(monitor, currentBinding
                && nativeAccess.permitsForPlan(plan, monitor.probeId(), row.probeVersion()));
        return new NativeMonitor(monitor.withTriggerEligibility(eligibility), row.probeVersion(), row.locked(), row.retired(), sample,
                trialPassed(row, sample), changes);
    }

    private MonitorProbe current(NativeRow row) {
        var probe = monitors.getObject().get(row.probeId());
        if (probe.getVersion() != row.probeVersion() || !probe.isManaged() || probe.getRetiredAt() != null) {
            throw new BusinessException(409, "AI_OPS_NATIVE_MONITOR_REVISION_CHANGED");
        }
        return probe;
    }

    private boolean trialPassed(NativeRow row, MonitorSample sample) {
        if (row.trialAfterRunId() == null || sample == null || sample.runId() <= row.trialAfterRunId()
                || sample.trusted() || sample.observedAt() == null || !MEASURED.contains(sample.status())
                || sample.metrics() == null) return false;
        String metric = row.definition().metric();
        return AiOpsCollectors.validReading(metric, METRICS.get(row.definition().kind()).get(metric), sample.metrics());
    }

    private MonitorProbeService.ProbeInput probeInput(NativeMonitorInput definition, boolean enabled) {
        var endpoint = AiOpsNetworkEndpoint.parse(definition.target());
        String config = endpoint.port() == null ? null : store.json(Map.of("port", endpoint.port()));
        String alert = store.json(Map.of("metric", definition.metric(), "comparator", definition.comparator(),
                "threshold", definition.threshold()));
        return new MonitorProbeService.ProbeInput(definition.name(), definition.kind(), enabled, endpoint.target(),
                config, definition.intervalSeconds(), definition.timeoutSeconds(), null, null, null, alert);
    }

    private NativeMonitorInput normalize(NativeScope scope, NativeMonitorInput input, NativeMonitorInput previous) {
        if (input == null) throw invalid("NATIVE_MONITOR_REQUIRED");
        String name = required(input.name(), 128, "NATIVE_MONITOR_NAME_INVALID");
        String kind = required(input.kind(), 16, "NATIVE_MONITOR_KIND_INVALID");
        var endpoint = AiOpsNetworkEndpoint.parse(input.target());
        // Calls must copy a saved canonical selection exactly. Parsing alone never grants access.
        if (!endpoint.value().equals(input.target()) || !scope.targets().contains(endpoint.value())) throw outside();
        if (!endpoint.supports(kind)) throw invalid("NATIVE_MONITOR_KIND_INVALID");
        String metric = required(input.metric(), 64, "NATIVE_MONITOR_METRIC_INVALID");
        if (!METRICS.get(kind).containsKey(metric)) throw invalid("NATIVE_MONITOR_METRIC_INVALID");
        String comparator = required(input.comparator(), 8, "NATIVE_MONITOR_COMPARATOR_INVALID");
        if (!AiOpsRules.COMPARATORS.contains(comparator)) throw invalid("NATIVE_MONITOR_COMPARATOR_INVALID");
        if (input.threshold() == null || !Double.isFinite(input.threshold())) throw invalid("NATIVE_MONITOR_THRESHOLD_INVALID");
        int interval = input.intervalSeconds() == null ? (previous == null ? 60 : previous.intervalSeconds()) : input.intervalSeconds();
        int timeout = input.timeoutSeconds() == null ? (previous == null ? 10 : previous.timeoutSeconds()) : input.timeoutSeconds();
        if (interval < 5 || interval > 86400) throw invalid("NATIVE_MONITOR_INTERVAL_INVALID");
        if (timeout < 1 || timeout > 120) throw invalid("NATIVE_MONITOR_TIMEOUT_INVALID");
        return new NativeMonitorInput(name, kind, endpoint.value(), metric, comparator, input.threshold(),
                interval, timeout, reason(scope.context() != null, input.reason()));
    }

    private NativeRow find(NativeScope scope, long probeId) {
        var row = store.nativeMonitor(scope.plan().id(), probeId).orElseThrow(AiOpsNativeMonitors::notFound);
        if (scope.context() != null && (row.retired() || !scope.allows(probeId, row.endpoint())
                || store.jdbc.queryForList("""
                        SELECT id FROM monitor_probe WHERE id=? AND created_by=? AND managed=TRUE
                        AND retired_at IS NULL AND kind IN ('HTTP','TCP','PING','BANDWIDTH')
                        """, Long.class, probeId, scope.plan().actorId()).isEmpty())) throw outside();
        return row;
    }

    private NativeRow writable(NativeScope scope, long probeId) {
        var row = find(scope, probeId);
        if (row.retired()) throw notFound();
        if (scope.context() != null && row.locked()) {
            throw new BusinessException(409, "AI_OPS_NATIVE_MONITOR_USER_LOCKED");
        }
        if (!scope.allows(probeId, row.endpoint())) throw outside();
        return row;
    }

    private NativeScope scope(long planId, AiToolContext context, boolean write) {
        var session = context == null ? null : sessions.requireNetwork(context, write);
        PlanRow plan = session == null ? store.plan(planId, write) : session.plan();
        if (plan.deleted()) throw new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND");
        if (write && (!plan.enabled() || !targets.actorActive(plan.actorId()))) throw outside();
        return new NativeScope(plan, session);
    }

    private record NativeScope(PlanRow plan, AiOpsSessionAccess.Scope context) {
        List<String> targets() { return context == null ? plan.networkTargets() : context.networkTargets(); }
        Long draftProbeId() { return context == null ? null : context.draftProbeId(); }
        boolean allows(long probeId, String endpoint) {
            return targets().contains(endpoint) && (draftProbeId() == null || draftProbeId() == probeId);
        }
    }

    private static String reason(AiToolContext context, String reason) {
        return reason(context != null, reason);
    }

    private static String reason(boolean required, String reason) {
        return required ? required(reason, 1024, "NATIVE_MONITOR_REASON_REQUIRED")
                : optional(reason, 1024, "NATIVE_MONITOR_REASON_INVALID");
    }

    private static BusinessException outside() {
        return new BusinessException(403, "AI_OPS_NATIVE_MONITOR_SCOPE_UNAVAILABLE");
    }

    private static BusinessException notFound() {
        return new BusinessException(404, "AI_OPS_NATIVE_MONITOR_NOT_FOUND");
    }
}
