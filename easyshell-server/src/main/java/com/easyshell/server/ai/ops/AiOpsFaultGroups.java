package com.easyshell.server.ai.ops;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsStore.IncidentRow;

/** Serializes observations of explicitly related rules without locking their monitor probes. */
@Component
@RequiredArgsConstructor
class AiOpsFaultGroups {
    private static final int DISPLAY_LIMIT = 8;
    private final AiOpsStore store;

    record Key(long planId, long rootRuleId, String agentId, long generation) {}
    record Group(Long incidentId, boolean correlated) {}

    Group lock(Key key) {
        store.jdbc.update("""
                INSERT INTO ai_ops_fault_group(plan_id,root_rule_id,agent_id,generation) VALUES(?,?,?,?)
                ON DUPLICATE KEY UPDATE incident_id=incident_id
                """, key.planId(), key.rootRuleId(), key.agentId(), key.generation());
        return store.jdbc.queryForObject("""
                SELECT incident_id,correlated FROM ai_ops_fault_group
                WHERE plan_id=? AND root_rule_id=? AND agent_id=? AND generation=? FOR UPDATE
                """, (rs, n) -> new Group(rs.getObject(1, Long.class), rs.getBoolean(2)),
                key.planId(), key.rootRuleId(), key.agentId(), key.generation());
    }

    boolean hasRelatedRules(Key key) {
        return store.optional("""
                SELECT r.id FROM ai_ops_rule r JOIN ai_ops_rule_instance i ON i.rule_id=r.id
                WHERE r.plan_id=? AND r.related_rule_id=? AND r.deleted=FALSE
                    AND i.agent_id=? AND i.generation=? AND i.status<>'RETIRED' LIMIT 1
                """, (rs, n) -> rs.getLong(1), key.planId(), key.rootRuleId(), key.agentId(), key.generation()).isPresent();
    }

    void pointTo(Key key, long incidentId, boolean correlated) {
        store.jdbc.update("""
                UPDATE ai_ops_fault_group SET incident_id=?,correlated=?
                WHERE plan_id=? AND root_rule_id=? AND agent_id=? AND generation=?
                """, incidentId, correlated, key.planId(), key.rootRuleId(), key.agentId(), key.generation());
    }

    void firing(long incidentId, long ruleId, long bindingVersion, Evidence evidence) {
        String json = store.json(evidence);
        store.jdbc.update("""
                INSERT INTO ai_ops_fault_signal(incident_id,rule_id,probe_id,probe_version,binding_version,latest_json)
                VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE probe_id=?,probe_version=?,binding_version=?,latest_json=?,
                    recovery_json=NULL,recovered_at=NULL
                """, incidentId, ruleId, evidence.probeId(), evidence.probeVersion(), bindingVersion, json,
                evidence.probeId(), evidence.probeVersion(), bindingVersion, json);
    }

    boolean recover(long incidentId, long ruleId, long bindingVersion, Evidence evidence) {
        String json = store.json(evidence);
        return store.jdbc.update("""
                UPDATE ai_ops_fault_signal SET latest_json=?,recovery_json=?,recovered_at=?
                WHERE incident_id=? AND rule_id=? AND probe_id=? AND probe_version=? AND binding_version=?
                    AND recovered_at IS NULL
                """, json, json, evidence.observedAt(), incidentId, ruleId, evidence.probeId(), evidence.probeVersion(),
                bindingVersion) == 1;
    }

    Evidence finalRecovery(long incidentId) {
        // Current read: transactions waiting for the group lock may have an older MySQL snapshot.
        String json = store.jdbc.queryForObject("""
                SELECT recovery_json FROM ai_ops_fault_signal WHERE incident_id=?
                ORDER BY CASE WHEN recovered_at IS NULL THEN 0 ELSE 1 END, recovered_at DESC,rule_id LIMIT 1 FOR UPDATE
                """, String.class, incidentId);
        return store.read(json, Evidence.class);
    }

    List<RelatedEvidence> evidence(IncidentRow incident) {
        if (incident.ruleId() == null) return List.of();
        return store.jdbc.query("""
                SELECT s.rule_id,s.latest_json,s.recovery_json,CASE
                    WHEN s.recovered_at IS NOT NULL THEN 'RECOVERED'
                    WHEN p.id IS NULL OR p.enabled=FALSE OR p.version<>s.probe_version OR p.retired_at IS NOT NULL
                        THEN 'UNVERIFIED'
                    ELSE 'FIRING' END AS signal_status
                FROM ai_ops_fault_signal s LEFT JOIN monitor_probe p ON p.id=s.probe_id
                WHERE s.incident_id=? AND s.rule_id<>?
                ORDER BY CASE WHEN s.recovered_at IS NULL THEN 0 ELSE 1 END,s.rule_id LIMIT ?
                """, (rs, n) -> new RelatedEvidence(rs.getLong(1), rs.getString(4),
                store.read(rs.getString(2), Evidence.class), store.read(rs.getString(3), Evidence.class)),
                incident.id(), incident.ruleId(), DISPLAY_LIMIT);
    }
}
