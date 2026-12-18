package com.easyshell.server.ai.ops;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.*;

import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.conflict;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.digest;

/** A projection for confirmation, never a grant. Rebuild it under the same locks before deleting anything. */
record MonitorPlanImpact(AiOpsStore store, AiOpsTargets targets) {
    record Impact(String token, int subscriptions, int exclusiveRules, int exclusiveProbes, int sharedProbes) {}
    record Snapshot(Impact impact, List<Long> sources, Set<Long> rules, Set<Long> hostRules,
                    Set<Long> probes, Set<Long> managed, Set<Long> shared) {}

    private record Probe(long id, long owner, long version, long revision, boolean managed, boolean retired,
                         String mode, boolean alert, Long consent) {}
    private record Rule(long id, long owner, long probe, long version, boolean retired) {}
    private record HostRule(long id, long version, long revision, boolean deleted, boolean locked) {}
    private record Link(String type, long plan, long probe, long version, boolean active, Long generation, Long rule) {}

    Snapshot lock(PlanRow plan) {
        var sources = new MonitorPlanBindings(store, targets).lockSources(plan.id(), List.of());
        var hostRules = store.jdbc.query("""
                SELECT id,version,probe_revision,deleted,locked FROM ai_ops_rule WHERE plan_id=? ORDER BY id FOR UPDATE
                """, (rs, n) -> new HostRule(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getBoolean(4),
                rs.getBoolean(5)), plan.id());
        var hosts = new TreeSet<Long>();
        for (var rule : hostRules) if (!rule.deleted()) hosts.add(rule.id());
        var jdbc = new NamedParameterJdbcTemplate(store.jdbc);
        // Include retired edges in the fingerprint: attach followed by detach is still a stale preview.
        var args = Map.of("ids", sources.isEmpty() ? List.of(-1L) : sources, "plan", plan.id());
        var probes = jdbc.query("""
                SELECT id,created_by,version,collection_revision,managed,retired_at,trigger_mode,
                    NULLIF(TRIM(alert_json),'') IS NOT NULL OR alert_state='FIRING',consume_shell_version
                FROM monitor_probe WHERE id IN (:ids) ORDER BY id
                """, args, (rs, n) -> new Probe(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getBoolean(5), rs.getTimestamp(6) != null, rs.getString(7), rs.getBoolean(8),
                rs.getObject(9, Long.class)));
        var rules = jdbc.query("""
                SELECT id,owner_id,probe_id,version,retired FROM monitor_trigger
                WHERE probe_id IN (:ids) ORDER BY id FOR UPDATE
                """, args, (rs, n) -> new Rule(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getBoolean(5)));
        var subs = jdbc.query("""
                SELECT s.* FROM monitor_subscription s WHERE s.plan_id=:plan OR s.trigger_id IN (
                    SELECT id FROM monitor_trigger WHERE probe_id IN (:ids))
                ORDER BY s.id FOR UPDATE
                """, args, MonitorBindings::subscription);
        var links = jdbc.query("""
                SELECT 'NETWORK' AS kind,plan_id,probe_id,link_version AS revision,linked AS active,generation,NULL AS rule_id
                    FROM ai_ops_network_probe WHERE plan_id=:plan OR probe_id IN (:ids)
                UNION ALL
                SELECT 'NATIVE',plan_id,probe_id,version,NOT retired,NULL,NULL
                    FROM ai_ops_native_monitor WHERE plan_id=:plan OR probe_id IN (:ids)
                UNION ALL
                SELECT 'HOST',plan_id,probe_id,rule_version,status<>'RETIRED',generation,rule_id
                    FROM ai_ops_rule_instance WHERE plan_id=:plan OR probe_id IN (:ids)
                ORDER BY kind,plan_id,probe_id
                """, args, (rs, n) -> new Link(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getBoolean(5), rs.getObject(6, Long.class), rs.getObject(7, Long.class)));

        var selected = new HashSet<Long>();
        var protectedRules = new HashSet<Long>();
        for (var sub : subs) {
            if (sub.retired()) continue;
            if (Objects.equals(sub.planId(), plan.id())) {
                if (!sub.supported() || !selected.add(sub.triggerId())) throw conflict("REFERENCES_CHANGED");
            } else {
                // Disabled, hidden and notification destinations still own their rule.
                protectedRules.add(sub.triggerId());
            }
        }
        var exclusive = new TreeSet<Long>();
        var attached = new HashSet<Long>();
        var external = new HashSet<Long>();
        var protectedProbes = new HashSet<Long>();
        int subscriptions = selected.size();
        for (var rule : rules) {
            if (rule.retired()) continue;
            boolean mine = selected.remove(rule.id());
            if (mine) {
                if (rule.owner() != plan.actorId()) throw conflict("REFERENCES_CHANGED");
                attached.add(rule.probe());
            }
            if (mine && !protectedRules.contains(rule.id())) exclusive.add(rule.id());
            else protectedProbes.add(rule.probe());
        }
        if (!selected.isEmpty()) throw conflict("REFERENCES_CHANGED");

        var managed = new TreeSet<Long>();
        for (var link : links) {
            if (!link.active()) continue;
            if (link.plan() != plan.id()) {
                protectedProbes.add(link.probe());
            } else if ("NETWORK".equals(link.type())) {
                subscriptions++;
                // The old network selector links an existing monitor; it never grants ownership of its collection.
                external.add(link.probe());
            } else {
                if ("HOST".equals(link.type())) subscriptions++;
                managed.add(link.probe());
            }
        }
        var manual = new TreeSet<Long>();
        var shared = new TreeSet<Long>();
        var seen = new HashSet<Long>();
        for (var probe : probes) {
            long id = probe.id();
            if (managed.contains(id)) {
                // A private execution grant may never be transferred or used to stop another owner's source.
                if (!probe.managed() || probe.owner() != plan.actorId() || protectedProbes.contains(id)) {
                    throw conflict("REFERENCES_CHANGED");
                }
                seen.add(id);
            } else if (attached.contains(id) || external.contains(id)) {
                if (probe.owner() != plan.actorId() || probe.retired()) {
                    if (attached.contains(id)) throw conflict("REFERENCES_CHANGED");
                    continue;
                }
                if (external.contains(id) || probe.managed() || probe.alert()
                        || !"LEGACY".equals(probe.mode()) || protectedProbes.contains(id)) {
                    shared.add(id);
                } else {
                    manual.add(id);
                }
            }
        }
        if (!seen.containsAll(managed)) throw conflict("REFERENCES_CHANGED");
        String token = digest(store.json(List.of(plan.actorId(), plan.id(), plan.version(), plan.wakeVersion(),
                plan.definition(), hostRules, probes, rules, subs, links)));
        return new Snapshot(new Impact(token, subscriptions, exclusive.size() + hosts.size(),
                manual.size() + managed.size(), shared.size()), sources, exclusive, hosts, manual, managed, shared);
    }
}
