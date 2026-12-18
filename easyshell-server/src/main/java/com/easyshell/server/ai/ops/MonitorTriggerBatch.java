package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.AiOpsModels.Evidence;
import com.easyshell.server.ai.ops.MonitorEvaluationWindow.Sample;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.easyshell.server.monitor.service.MonitorPassiveMembership;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.easyshell.server.ai.ops.AiOpsIncidents.breach;
import static com.easyshell.server.ai.ops.AiOpsStore.time;

/** One transaction, one source, an ordered prefix of its unfinished runs. */
final class MonitorTriggerBatch {
    private static final int RUN_LIMIT = 32;
    private static final int RULE_READING_LIMIT = 64;
    private final AiOpsStore store;
    private final NamedParameterJdbcTemplate queries;
    private final long probeId;
    private Run head;

    MonitorTriggerBatch(AiOpsStore store, NamedParameterJdbcTemplate queries, long probeId) {
        this.store = store;
        this.queries = queries;
        this.probeId = probeId;
    }

    private record Probe(long owner, long revision, long cutover, String kind, String target, String agent,
                         Long generation, boolean consumable, boolean shadow, MonitorPassiveContract passive, int interval) {}
    private record Run(long id, long version, long revision, int attempts, boolean due, LocalDateTime finished,
                       String status, boolean valid, String result, String intent, LocalDateTime slot) {}
    record Signal(long episode, boolean recovered, Evidence evidence, List<Evidence.Member> covered) {}

    /** A command already holds the source mutex and needs the pre-toggle state in its own transaction. */
    static void evaluateLocked(AiOpsStore store, long probeId) {
        new MonitorTriggerBatch(store, new NamedParameterJdbcTemplate(store.jdbc), probeId).evaluate(true);
    }

    boolean evaluate() {
        return evaluate(false);
    }

    private boolean evaluate(boolean alreadyLocked) {
        Probe probe = probe(alreadyLocked);
        if (probe == null) return false;
        var runs = runs(alreadyLocked ? RUN_LIMIT + 1 : RUN_LIMIT);
        if (runs.isEmpty() || !runs.get(0).due()) return false;
        head = runs.get(0);
        int count = 1;
        while (count < runs.size() && runs.get(count).due() && runs.get(count).revision() == head.revision()) count++;
        // A toggle is all-or-nothing. Avoid speculative writes when the drain check would reject it.
        if (alreadyLocked && (count < runs.size() || count > RUN_LIMIT)) return false;
        var triggers = triggers(probe, runs.get(count - 1));
        if (alreadyLocked && triggers.size() * count > RULE_READING_LIMIT) return false;

        // On high fan-out sources finish the head before touching younger runs. Each trigger's
        // last_run_id is its durable cursor; the raw run remains protected until the final page.
        if (count > 1 && triggers.size() * count > RULE_READING_LIMIT) {
            count = Math.max(1, RULE_READING_LIMIT / triggers.size());
            triggers = triggers(probe, runs.get(count - 1));
        }
        boolean partial = triggers.size() > RULE_READING_LIMIT;
        if (partial) triggers = triggers.subList(0, RULE_READING_LIMIT);
        var prefix = runs.subList(0, count);
        if (!triggers.isEmpty()) advance(probe, prefix, triggers);
        if (partial) return true;
        int done = queries.update("""
                UPDATE monitor_probe_run SET evaluation_state='DONE',evaluate_after=NULL
                WHERE probe_id=:probe AND id IN (:runs) AND evaluation_state IN ('PENDING','FAILED')
                """, Map.of("probe", probeId, "runs", prefix.stream().map(Run::id).toList()));
        if (done != count) throw new IllegalStateException("Monitor evaluation prefix changed under lock");
        return count == RUN_LIMIT || count < runs.size() && runs.get(count).due();
    }

    void backoff() {
        if (head == null || store.jdbc.queryForList("""
                SELECT id FROM monitor_probe WHERE id=? FOR UPDATE SKIP LOCKED
                """, Long.class, probeId).isEmpty()) return;
        int seconds = Math.min(300, 5 << Math.min(head.attempts(), 6));
        store.jdbc.update("""
                UPDATE monitor_probe_run SET evaluation_state='FAILED',evaluation_attempts=evaluation_attempts+1,
                    evaluate_after=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6))
                WHERE probe_id=? AND id=? AND evaluation_attempts=? AND evaluation_state IN ('PENDING','FAILED')
                """, seconds, probeId, head.id(), head.attempts());
    }

    private Probe probe(boolean alreadyLocked) {
        return store.optional("""
                SELECT created_by,collection_revision,trigger_cutover_run_id,kind,target,config_json,target_agent_id,
                    target_generation,trigger_mode,retired_at,managed,consume_shell_version,result_contract_json,
                    interval_seconds,alert_json,script_content IS NULL AS script_free
                FROM monitor_probe WHERE id=?
                """ + (alreadyLocked ? "" : " FOR UPDATE SKIP LOCKED"), (rs, n) -> {
            long revision = rs.getLong("collection_revision");
            String kind = rs.getString("kind");
            // A source stop prevents new marks and delivery, but committed runs still own their old revision.
            boolean allowed = time(rs, "retired_at") == null && !rs.getBoolean("managed")
                    && (!"SHELL".equals(kind) || Objects.equals(rs.getObject("consume_shell_version", Long.class), revision));
            return new Probe(rs.getLong("created_by"), revision, rs.getLong("trigger_cutover_run_id"), kind,
                    target(kind, rs.getString("target"), rs.getString("config_json")), rs.getString("target_agent_id"),
                    rs.getObject("target_generation", Long.class), allowed, "SHADOW".equals(rs.getString("trigger_mode")),
                    MonitorPassiveContract.read(store, rs), rs.getInt("interval_seconds"));
        }, probeId).orElse(null);
    }

    private String target(String kind, String host, String config) {
        // Match the executor's observed endpoint, including manual URL overrides and TCP ports.
        return switch (kind) {
            case "HTTP", "BANDWIDTH" -> object(config).path("url").asText(host);
            case "TCP" -> (host.contains(":") ? "[" + host + "]" : host) + ":" + object(config).path("port").asInt();
            default -> host;
        };
    }

    private List<Run> runs(int limit) {
        return store.jdbc.query("""
                SELECT r.id,r.probe_version,r.collection_revision,r.evaluation_attempts,
                    r.evaluate_after<=CURRENT_TIMESTAMP(6) AS due,r.finished_at,r.status,r.reading_valid,r.result_json,
                    r.run_intent,r.scheduled_for
                FROM monitor_probe_run r /*! FORCE INDEX (idx_monitor_run_evaluation_order) */
                WHERE r.probe_id=? AND r.evaluation_state IN ('PENDING','FAILED')
                    AND NOT EXISTS (SELECT 1 FROM monitor_probe_run active_run WHERE active_run.probe_id=r.probe_id
                        AND active_run.status='RUNNING' AND active_run.id<r.id)
                ORDER BY r.id LIMIT ?
                """, (rs, n) -> new Run(rs.getLong("id"), rs.getLong("probe_version"), rs.getLong("collection_revision"),
                rs.getInt("evaluation_attempts"), rs.getBoolean("due"), time(rs, "finished_at"), rs.getString("status"),
                rs.getBoolean("reading_valid"), rs.getString("result_json"), rs.getString("run_intent"),
                time(rs, "scheduled_for")), probeId, limit);
    }

    private List<Trigger> triggers(Probe probe, Run last) {
        if (!probe.consumable() || last.id() <= probe.cutover() || last.revision() != probe.revision()) return List.of();
        return store.jdbc.query("""
                SELECT * FROM monitor_trigger WHERE probe_id=? AND owner_id=? AND collection_revision=?
                    AND retired=FALSE AND enabled=TRUE AND last_run_id<? AND after_run_id<?
                ORDER BY id LIMIT ? FOR UPDATE
                """, (rs, n) -> new Trigger(rs, store), probeId, probe.owner(), probe.revision(), last.id(), last.id(),
                RULE_READING_LIMIT + 1);
    }

    private void advance(Probe probe, List<Run> runs, List<Trigger> triggers) {
        var byMetric = new LinkedHashMap<String, List<Trigger>>();
        boolean passive = MonitorPassiveContract.passive(probe.kind());
        var live = probe.passive() == null ? null : probe.passive().membership(store);
        for (var trigger : triggers) {
            if (live != null) prepareScope(probe, trigger, live);
            byMetric.computeIfAbsent(trigger.metric, key -> new ArrayList<>()).add(trigger);
        }
        var signals = new LinkedHashMap<Long, List<Signal>>();
        for (Run run : runs) {
            if (run.id() <= probe.cutover()) continue;
            boolean measured = run.valid() && run.finished() != null && ("HEALTHY".equals(run.status())
                    || "UNHEALTHY".equals(run.status()) && MonitorObservation.NETWORK_KINDS.contains(probe.kind()));
            JsonNode metrics = measured ? object(run.result()) : MissingNode.getInstance();
            var window = live != null && measured && "PASSIVE".equals(run.intent())
                    ? MonitorPassiveWindow.read(probe.passive(), live, run.finished(), metrics) : null;
            byMetric.forEach((key, rules) -> {
                var metric = metrics.path(key);
                var number = metric.path("value");
                double value = number.doubleValue();
                String unit = metric.path("unit").asText("");
                boolean valid = number.isNumber() && Double.isFinite(value)
                        && key.equals(metric.path("key").asText(key));
                var sample = valid ? new Sample(run.id(), run.version(), run.finished(), value, unit,
                        window == null ? null : window.members()) : null;
                for (Trigger rule : rules) {
                    if (run.id() <= rule.after || run.id() <= rule.last) continue;
                    rule.last = run.id();
                    var reading = (rule.unit == null || rule.unit.equals(unit)) && (!passive || window != null) ? sample : null;
                    if (rule.window == null) {
                        decide(probe, rule, reading, window, signals);
                    } else if ("SKIPPED".equals(run.intent()) || (passive ? "PASSIVE" : "SCHEDULED").equals(run.intent())) {
                        rule.window.accept(run.slot(), probe.interval(), reading, selected -> {
                            var proof = passive && selected != null && live != null
                                    ? new MonitorPassiveWindow(probe.passive(), live, selected.members()) : null;
                            // A delayed or empty final slot cannot extend the freshness of a heartbeat.
                            if (proof != null && run.finished() != null) proof = proof.after(run.finished().minusSeconds(90));
                            decide(probe, rule, selected, proof, signals);
                        });
                    }
                }
            });
        }
        // The outbox reads the episode at batch entry to identify any already-recorded firing.
        if (!signals.isEmpty()) new MonitorTriggerOutbox(store).write(queries, probe.owner(), probe.revision(), signals);
        store.jdbc.batchUpdate("""
                UPDATE monitor_trigger SET last_run_id=?,hit_count=?,clear_count=?,firing=?,episode=?,
                    last_fired_at=?,last_recovered_at=?,member_state_json=?,window_state_json=?,window_run_id=?,
                    updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                """, triggers.stream().map(t -> new Object[]{t.last, t.hits, t.clears, t.firing, t.episode,
                t.firedAt, t.recoveredAt, store.json(t.members), t.window == null ? null : store.json(t.window.checkpoint()),
                t.windowRun, t.id}).toList());
    }

    private void decide(Probe probe, Trigger rule, Sample sample, MonitorPassiveWindow window,
                        Map<Long, List<Signal>> signals) {
        var decision = MonitorPassiveContract.passive(probe.kind()) ? rule.passive(sample, window) : null;
        if (rule.window != null && sample != null && (decision == null || decision.proof() != null)) {
            // The evaluation cursor also consumes manual and incomplete samples. Only promote a closed window.
            rule.windowRun = sample.run();
        }
        boolean signal = decision == null ? rule.advance(sample) : rule.transition(sample, decision.hits(), decision.clear());
        if (!signal || probe.shadow() || sample == null) return;
        var evidence = new Evidence(probeId, sample.version(), sample.run(), probe.kind(), probe.target(),
                probe.agent(), probe.generation(), sample.finished(), rule.metric, decision == null ? sample.value() : decision.value(),
                sample.unit(), rule.comparator, rule.threshold, decision == null ? null : decision.proof());
        signals.computeIfAbsent(rule.id, id -> new ArrayList<>())
                .add(new Signal(rule.episode, !rule.firing, evidence, decision == null ? List.of() : decision.covered()));
    }

    private void prepareScope(Probe probe, Trigger rule, MonitorPassiveMembership live) {
        if (rule.members != null && rule.members.current(live)) return;
        // A different membership is a different measurement population. It cannot confirm recovery,
        // inherit a partial streak or receive a continuation of the old investigation.
        if (!probe.shadow() && (rule.members != null || rule.firing)) {
            var bindings = new MonitorBindings(store);
            var subscriptions = bindings.lock(rule.id);
            store.fenceMonitorStarts(probeId, rule.id, null, null);
            for (var sub : subscriptions) {
                if (!sub.retired()) bindings.invalidate(probe.owner(), sub, rule.last, "SCOPE_CHANGED");
            }
        }
        rule.members = MonitorPassiveState.empty(live);
        if (rule.window != null) rule.window.reset();
        rule.windowRun = null;
        rule.firing = false;
        rule.hits = rule.clears = 0;
    }

    private JsonNode object(String json) {
        if (json != null && !json.isBlank()) {
            try {
                var node = store.read(json, JsonNode.class);
                if (node != null && node.isObject()) return node;
            } catch (IllegalStateException malformed) {
                // An unreadable sample breaks continuity, just like a missing metric.
                if (!(malformed.getCause() instanceof JsonProcessingException)) throw malformed;
            }
        }
        return MissingNode.getInstance();
    }

    private static final class Trigger {
        final long id;
        final long after;
        final LocalDateTime measureAfter;
        final String metric;
        final String unit;
        final String comparator;
        final double threshold;
        final double recovery;
        final int consecutive;
        final int recoveryConsecutive;
        final MonitorEvaluationWindow window;
        Long windowRun;
        long last;
        int hits;
        int clears;
        boolean firing;
        long episode;
        LocalDateTime firedAt;
        LocalDateTime recoveredAt;
        MonitorPassiveState members;

        Trigger(ResultSet rs, AiOpsStore store) throws SQLException {
            id = rs.getLong("id");
            after = rs.getLong("after_run_id");
            measureAfter = time(rs, "measure_after");
            metric = rs.getString("metric");
            unit = rs.getString("unit");
            comparator = rs.getString("comparator");
            threshold = rs.getDouble("threshold");
            recovery = Objects.requireNonNullElse(rs.getObject("recovery_threshold", Double.class), threshold);
            consecutive = rs.getInt("consecutive");
            recoveryConsecutive = rs.getInt("recovery_consecutive");
            if (consecutive < 1 || recoveryConsecutive < 1 || !Double.isFinite(threshold) || !Double.isFinite(recovery)
                    || !(AiOpsRules.COMPARATORS.contains(comparator) || "NE".equals(comparator))) {
                throw new IllegalStateException("Invalid monitor trigger condition");
            }
            last = rs.getLong("last_run_id");
            Integer seconds = rs.getObject("window_seconds", Integer.class);
            window = seconds == null ? null : new MonitorEvaluationWindow(seconds, last <= after ? null
                    : store.read(rs.getString("window_state_json"), MonitorEvaluationWindow.Checkpoint.class));
            windowRun = window == null || last <= after ? null : rs.getObject("window_run_id", Long.class);
            hits = rs.getInt("hit_count");
            clears = rs.getInt("clear_count");
            firing = rs.getBoolean("firing");
            episode = rs.getLong("episode");
            firedAt = time(rs, "last_fired_at");
            recoveredAt = time(rs, "last_recovered_at");
            members = store.read(rs.getString("member_state_json"), MonitorPassiveState.class);
            if (members != null && last <= after) {
                // Condition replacements and resume move the fence; retain provenance, never a prior streak.
                members.reset();
                hits = clears = 0;
            }
        }

        MonitorPassiveState.Decision passive(Sample sample, MonitorPassiveWindow window) {
            if (members == null) return MonitorPassiveState.Decision.MISSING;
            boolean matches = sample != null && window != null && "%".equals(unit) && metric.equals(window.contract().metric());
            return members.advance(matches ? window.after(measureAfter) : null, matches ? sample.run() : 0,
                    comparator, threshold, recovery, consecutive, hits, firing);
        }

        /** Only a real breach can arm a new or resumed destination during an existing episode. */
        boolean advance(Sample sample) {
            boolean hit = sample != null && breach(comparator, sample.value(), threshold);
            return transition(sample, hit ? Math.min(consecutive - 1, hits) + 1 : 0,
                    firing && sample != null && !hit && !breach(comparator, sample.value(), recovery));
        }

        boolean transition(Sample run, int count, boolean clear) {
            hits = count;
            clears = clear ? clears + 1 : 0;
            if (!firing && hits >= consecutive) {
                firing = true;
                episode++;
                firedAt = run.finished();
            } else if (firing && clears >= recoveryConsecutive) {
                firing = false;
                clears = 0;
                recoveredAt = run.finished();
                return true;
            }
            return firing && hits > 0;
        }
    }
}
