package com.easyshell.server.ai.ops;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.*;

/** Explicit handoff of a standalone manual Shell alert. No plan, collector or network grant is transferable. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
class MonitorAlertAdoption {
    enum Action { SHADOW, CUTOVER, ROLLBACK, FREEZE }
    record Change(Action action, Long probeVersion, Long collectionRevision, Long triggerId, Boolean allowShell,
                  String impactToken) {}
    record Result(String mode, long probeVersion, long collectionRevision, long triggerId, long afterRunId,
                  boolean frozen, int affectedRules) {}

    private record Legacy(String name, String state, long fence, boolean enabled) {}
    private record Rule(long id, long owner, long revision, String metric, String unit, String comparator,
                        double threshold, boolean simple, boolean firing, long lastRun) {}

    private final AiOpsStore store;
    private final AiOpsIncidentContext context;
    private final MonitorTriggerPolicy policy;
    private final MonitorBindings bindings;
    private final MonitorProbeAccess access;

    MonitorAlertAdoption(AiOpsStore store, AiOpsTargets targets, AiOpsIncidentContext context, MonitorProbeAccess access) {
        this.store = store;
        this.context = context;
        this.access = access;
        policy = new MonitorTriggerPolicy(store, targets);
        bindings = new MonitorBindings(store);
    }

    public Result change(long actor, long probeId, Change request) {
        if (request == null || request.action() == null || request.probeVersion() == null
                || request.collectionRevision() == null) throw invalid("ADOPTION");
        policy.active(actor);
        Source source = policy.lock(actor, probeId);
        if (source.version() != request.probeVersion() || source.revision() != request.collectionRevision()) {
            throw conflict("PROBE_CHANGED");
        }
        // Old network links can be installed independently by syncNetwork and by AI endpoint reuse.
        if (!source.shell() || source.agent() == null || source.generation() == null || source.generation() <= 0) {
            throw conflict("ADOPTION_UNSUPPORTED");
        }
        Legacy legacy = store.optional("""
                SELECT name,alert_state,trigger_cutover_run_id,enabled,target FROM monitor_probe
                WHERE id=? AND NULLIF(TRIM(script_content),'') IS NOT NULL
                """, (rs, n) -> {
            if (!source.agent().equals(rs.getString("target"))) throw conflict("ADOPTION_UNSUPPORTED");
            return new Legacy(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getBoolean(4));
        }, probeId).orElseThrow(() -> conflict("ADOPTION_UNSUPPORTED"));
        boolean shadow = request.action() == Action.SHADOW;
        boolean rollback = request.action() == Action.ROLLBACK;
        boolean expectedMode = switch (request.action()) {
            case SHADOW -> "LEGACY".equals(source.mode());
            case CUTOVER -> "SHADOW".equals(source.mode());
            case ROLLBACK -> "SHADOW".equals(source.mode()) || "ACTIVE".equals(source.mode());
            case FREEZE -> "ACTIVE".equals(source.mode());
        };
        if (!expectedMode || shadow != (request.triggerId() == null)) throw conflict("ADOPTION_CHANGED");
        if (!rollback && !legacy.enabled()) throw conflict("PROBE_DISABLED");
        if (shadow || request.action() == Action.CUTOVER) {
            if (!Boolean.TRUE.equals(request.allowShell()) || (shadow ? source.consent() != null : !source.allowed())) {
                throw conflict("SHELL_NOT_AUTHORIZED");
            }
            requireTarget(source);
        }
        requireDrained(probeId);
        if (legacy.state() != null && !"RESOLVED".equals(legacy.state())) throw conflict("ALERT_ACTIVE");
        var rules = store.jdbc.query("""
                SELECT * FROM monitor_trigger WHERE probe_id=? AND retired=FALSE ORDER BY id FOR UPDATE
                """, (rs, n) -> new Rule(rs.getLong("id"), rs.getLong("owner_id"), rs.getLong("collection_revision"),
                rs.getString("metric"), rs.getString("unit"), rs.getString("comparator"), rs.getDouble("threshold"),
                rs.getBoolean("enabled") && rs.getInt("consecutive") == 1 && rs.getInt("recovery_consecutive") == 1
                        && rs.getObject("recovery_threshold") == null && rs.getObject("window_seconds") == null,
                rs.getBoolean("firing"), rs.getLong("last_run_id")), probeId);
        if (rules.stream().anyMatch(rule -> rule.owner() != actor)) throw conflict("REFERENCES_CHANGED");
        if (rules.stream().anyMatch(Rule::firing)) throw conflict("ALERT_ACTIVE");
        long boundary = Math.max(legacy.fence(), bindings.boundary(probeId));
        for (Rule rule : rules) boundary = Math.max(boundary, rule.lastRun());
        if (shadow) {
            if (!rules.isEmpty()) throw conflict("REFERENCES_CHANGED");
            return shadow(actor, source, legacy, boundary);
        }

        long trigger = request.triggerId();
        if (request.action() == Action.FREEZE) {
            var impact = access.preview(actor, source);
            if (!Objects.equals(impact.adoptionTriggerId(), trigger) || !impact.token().equals(request.impactToken())) {
                throw conflict("IMPACT_CHANGED");
            }
            // Explicit fallback for configurations the legacy alert cannot represent. Keep ACTIVE suppression,
            // the queue, all bindings and the old alert intact; never choose one of several rules for the owner.
            store.jdbc.update("""
                    UPDATE monitor_probe SET enabled=FALSE,next_run_at=NULL,version=version+1,updated_at=CURRENT_TIMESTAMP(6)
                    WHERE id=?
                    """, probeId);
            bindings.triggerChange(actor, trigger, "ADOPT_FREEZE");
            return new Result(source.mode(), source.version() + 1, source.revision(), trigger, boundary, true, rules.size());
        }
        if (!Objects.equals(access.adoptionTrigger(actor, source), trigger)) throw conflict("ADOPTION_CHANGED");
        boolean abort = rollback && "SHADOW".equals(source.mode());
        if (rules.isEmpty() ? !abort : rules.size() != 1 || rules.get(0).id() != trigger) {
            throw conflict("ADOPTION_NOT_REVERSIBLE");
        }
        var subscriptions = bindings.lock(trigger);
        bindings.requireVisible(subscriptions, Map.of());
        if (!abort) {
            Rule rule = rules.get(0);
            requireEquivalent(source, legacy, rule, subscriptions);
            if (!rollback) requireShadowReading(source, legacy, rule, boundary);
        }

        String mode = rollback ? "LEGACY" : "ACTIVE";
        for (var sub : subscriptions) {
            if (sub.retired()) continue;
            if (rollback) {
                bindings.detach(actor, sub, "ADOPT_ROLLBACK");
            } else {
                store.jdbc.update("UPDATE monitor_subscription SET after_run_id=?,version=version+1 WHERE id=?",
                        boundary, sub.id());
                bindings.subscriptionChange(actor, sub.id(), "ADOPT_CUTOVER");
            }
        }
        store.jdbc.update("""
                UPDATE monitor_trigger SET version=version+1,retired=?,enabled=?,after_run_id=?,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=?
                """, rollback, !rollback, boundary, trigger);
        return transition(actor, source, trigger, mode, boundary, rollback ? "ADOPT_ROLLBACK" : "ADOPT_CUTOVER");
    }

    private Result shadow(long actor, Source source, Legacy legacy, long boundary) {
        var input = legacyInput(source, legacy);
        long trigger = store.insert("""
                INSERT INTO monitor_trigger(probe_id,probe_version,collection_revision,owner_id,name,metric,unit,
                    comparator,threshold,after_run_id,last_run_id) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """, source.id(), source.version(), source.revision(), actor, input.name(), input.metric(),
                policy.unit(source, input.metric()), input.comparator(), input.threshold(), boundary, boundary);
        var destinations = new LinkedHashMap<String, Long>();
        input.notifyChannels().forEach(key -> destinations.put("NOTIFY:" + key, null));
        bindings.replace(actor, source, trigger, List.of(), destinations, input.metric(), false, boundary);
        return transition(actor, source, trigger, "SHADOW", boundary, "ADOPT_SHADOW");
    }

    private Result transition(long actor, Source source, long trigger, String mode, long boundary, String action) {
        // One source lock covers run allocation, completion, evaluation and the handoff. The legacy state
        // remains intact; both sides must be clear before changing which side owns the next edge.
        store.jdbc.update("""
                UPDATE monitor_probe SET trigger_mode=?,trigger_cutover_run_id=?,consume_shell_version=?,
                    version=version+1,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, mode, boundary, "LEGACY".equals(mode) ? null : source.revision(), source.id());
        bindings.triggerChange(actor, trigger, action);
        return new Result(mode, source.version() + 1, source.revision(), trigger, boundary, false, 1);
    }

    private MonitorTriggerCommands.Input legacyInput(Source source, Legacy legacy) {
        if (source.alert() == null || source.alert().isBlank()) throw invalid("ALERT");
        var condition = context.triggerCondition(source.kind(), source.alert(), () -> 0);
        if (condition == null || !AiOpsRules.COMPARATORS.contains(condition.comparator())) throw invalid("ALERT");
        var alert = store.read(source.alert(), JsonNode.class);
        if (!alert.path("metric").isTextual() || alert.has("notifyChannels") && !alert.path("notifyChannels").isArray()) {
            throw invalid("ALERT");
        }
        for (var channel : alert.path("notifyChannels")) {
            if (!channel.isTextual()) throw invalid("ALERT");
        }
        var channels = policy.notifications(source.alert()).stream().map(key -> key.substring("NOTIFY:".length())).toList();
        return normalize(new MonitorTriggerCommands.Input("adopt:" + source.id(), source.version(), null, legacy.name(),
                condition.metric(), condition.comparator(), condition.threshold(), 1, null, 1, true,
                List.of(), channels, true), true);
    }

    private void requireEquivalent(Source source, Legacy legacy, Rule rule, List<MonitorBindings.Subscription> subs) {
        var input = legacyInput(source, legacy);
        var expected = policy.notifications(source.alert());
        if (!source.allowed() || rule.revision() != source.revision() || !rule.simple()
                || !input.metric().equals(rule.metric()) || !input.comparator().equals(rule.comparator())
                || input.threshold() != rule.threshold() || !policy.unit(source, rule.metric()).equals(rule.unit())
                || subs.size() != expected.size() || subs.stream().anyMatch(sub ->
                    !sub.enabled() || sub.retired() || sub.binding() != 1 || !expected.contains(sub.destination())
                    || !sub.metric().equals(rule.metric()) || !Objects.equals(sub.agent(), source.agent())
                    || !Objects.equals(sub.generation(), source.generation()))) {
            throw conflict("ADOPTION_NOT_REVERSIBLE");
        }
    }

    private void requireShadowReading(Source source, Legacy legacy, Rule rule, long boundary) {
        if (boundary <= legacy.fence() || rule.lastRun() != boundary) throw conflict("SHADOW_READING_REQUIRED");
        var metric = store.optional("""
                SELECT result_json FROM monitor_probe_run WHERE probe_id=? AND id=? AND collection_revision=?
                    AND evaluation_state='DONE' AND reading_valid=TRUE AND status='HEALTHY' AND result_json IS NOT NULL
                """, (rs, n) -> store.read(rs.getString(1), JsonNode.class).path(rule.metric()),
                source.id(), boundary, source.revision()).orElseThrow(() -> conflict("SHADOW_READING_REQUIRED"));
        var value = metric.path("value");
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())
                || !rule.metric().equals(metric.path("key").asText()) || !rule.unit().equals(metric.path("unit").asText(""))
                || AiOpsIncidents.breach(rule.comparator(), value.doubleValue(), rule.threshold())) {
            throw conflict("SHADOW_READING_REQUIRED");
        }
    }

    private void requireTarget(Source source) {
        // A dispatch may already hold the identity lock and be about to acquire the probe lock.
        if (!store.optional("""
                SELECT h.agent_id,a.id FROM host_identity h JOIN agent a ON a.id=h.agent_id
                WHERE h.agent_id=? AND h.active=1 AND h.generation=? FOR UPDATE SKIP LOCKED
                """, (rs, n) -> source.agent().equals(rs.getString(1)) && source.agent().equals(rs.getString(2)),
                source.agent(), source.generation()).orElse(false)) throw conflict("TARGET_CHANGED");
    }

    private void requireDrained(long probe) {
        bindings.drained(probe);
        if (exists("""
                SELECT 1 FROM monitor_probe_run WHERE probe_id=? AND
                    (status='RUNNING' OR dispatch_state IN ('UNBOUND','BOUND','UNKNOWN','LEGACY'))
                """, probe) || exists("""
                SELECT 1 FROM monitor_probe_dispatch d LEFT JOIN job j ON j.task_id=d.task_id
                LEFT JOIN job_send_attempt a ON a.job_id=j.id
                WHERE d.evidence_ref LIKE ? AND (j.status IS NULL OR j.status IN (0,1,6) OR a.state IN ('SEND_STARTED','UNKNOWN'))
                """, "monitor_probe:" + probe + ":%")) throw conflict("DISPATCH_PENDING");
        if (exists("""
                SELECT 1 FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                JOIN monitor_delivery d ON d.subscription_id=s.id
                WHERE t.probe_id=? AND d.status NOT IN ('DONE','SENT','SKIPPED')
                """, probe)) throw conflict("DELIVERY_PENDING");
        if (exists("SELECT 1 FROM ai_ops_rule_instance WHERE probe_id=?", probe)
                || exists("SELECT 1 FROM ai_ops_native_monitor WHERE probe_id=?", probe)
                || exists("SELECT 1 FROM ai_ops_network_probe WHERE probe_id=?", probe)
                || exists("SELECT 1 FROM ai_ops_network_reuse WHERE probe_id=?", probe)
                || exists("SELECT 1 FROM ai_ops_signal_state WHERE probe_id=?", probe)
                || exists("""
                    SELECT 1 FROM ai_ops_incident i LEFT JOIN ai_ops_start s ON s.incident_id=i.id
                    WHERE i.probe_id=? AND (i.status='FIRING' OR s.status IN ('PENDING','STARTING','RUNNING','WAITING'))
                    """, probe)) throw conflict("REFERENCES_CHANGED");
        // An outstanding request may still name a probe whose reconciler instance has since been replaced.
        store.jdbc.query("SELECT probes_json FROM ai_ops_collector_consent WHERE completed=FALSE AND probes_json LIKE ?", rs -> {
            try {
                var grants = store.read(rs.getString(1), JsonNode.class);
                if (grants == null || !grants.isArray()) throw conflict("APPROVAL_PENDING");
                for (var grant : grants) {
                    if (grant.path("probeId").asLong() == probe) throw conflict("APPROVAL_PENDING");
                }
            } catch (IllegalStateException malformed) {
                throw conflict("APPROVAL_PENDING");
            }
        }, "%" + probe + "%");
    }

    private boolean exists(String sql, Object... args) {
        return !store.jdbc.queryForList(sql + " LIMIT 1", Integer.class, args).isEmpty();
    }
}
