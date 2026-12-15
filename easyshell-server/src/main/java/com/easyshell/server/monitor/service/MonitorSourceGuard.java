package com.easyshell.server.monitor.service;

import com.easyshell.server.ai.ops.MonitorSourceFence;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.model.MonitorProbe;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Objects;

/** Internal mutation fence, also used by legacy plan reconciliation. The caller owns the probe mutex. */
final class MonitorSourceGuard {
    private final JdbcTemplate jdbc;
    private final MonitorSourceFence fence;

    MonitorSourceGuard(JdbcTemplate jdbc, MonitorSourceFence fence) {
        this.jdbc = jdbc;
        this.fence = fence;
    }

    boolean switchCollection(MonitorProbe probe, long actor, long version, boolean enabled) {
        if (actor <= 0 || !exists("SELECT id FROM sys_user WHERE id=? AND status=1", actor)) {
            throw new BusinessException(403, "ACCESS_DENIED");
        }
        if (probe.isManaged() || !Objects.equals(actor, probe.getCreatedBy())) {
            throw new BusinessException(404, "MONITOR_PROBE_NOT_FOUND");
        }
        if (version != probe.getVersion()) throw conflict("MONITOR_PROBE_CHANGED");
        if (probe.isEnabled() == enabled) return false;
        // Stopping must work even after losing the target or while a send is unresolved.
        if (enabled && !currentTarget(probe)) throw conflict("MONITOR_TARGET_CHANGED");
        fence.apply(probe.getId(), enabled);
        return true;
    }

    private boolean currentTarget(MonitorProbe probe) {
        String agent = probe.getTargetAgentId();
        Long generation = probe.getTargetGeneration();
        if ("SHELL".equals(probe.getKind()) || "HEARTBEAT".equals(probe.getKind())) {
            if (agent == null || generation == null || generation <= 0 || !agent.equals(probe.getTarget())) return false;
            // Database equality can be case insensitive. Require both stored identities to match exactly.
            return Boolean.TRUE.equals(jdbc.query("""
                    SELECT h.agent_id,a.id FROM host_identity h JOIN agent a ON a.id=h.agent_id
                    WHERE h.agent_id=? AND h.active=1 AND h.generation=?
                    """, rs -> rs.next() && agent.equals(rs.getString(1)) && agent.equals(rs.getString(2)),
                    agent, generation));
        }
        if (agent != null || generation != null) return false;
        if ("CLUSTER".equals(probe.getKind())) {
            try {
                long cluster = Long.parseLong(probe.getTarget());
                return cluster > 0 && Long.toString(cluster).equals(probe.getTarget())
                        && exists("SELECT id FROM cluster WHERE id=?", cluster);
            } catch (NumberFormatException invalid) {
                return false;
            }
        }
        return MonitorObservation.NETWORK_KINDS.contains(probe.getKind());
    }

    record Sampling(String kind, String target, String agent, Long generation, String script, String contract,
                    String config, int interval, int timeout) {
        static Sampling of(MonitorProbe probe) {
            return new Sampling(probe.getKind(), probe.getTarget(), probe.getTargetAgentId(), probe.getTargetGeneration(),
                    probe.getScriptContent(), probe.getResultContractJson(), probe.getConfigJson(),
                    probe.getIntervalSeconds(), probe.getTimeoutSeconds());
        }
    }

    boolean checkUpdate(MonitorProbe probe, Sampling before, boolean enabled, String alert) {
        boolean changed = !before.equals(Sampling.of(probe));
        boolean configuration = changed || enabled != probe.isEnabled() || !Objects.equals(alert, probe.getAlertJson());
        // A stale edit form must not silently lift an owner's stop. Only the versioned command can resume.
        if (!probe.isManaged() && !enabled && probe.isEnabled()) throw conflict("MONITOR_SOURCE_SWITCH_REQUIRED");
        if (configuration) requireUnshared(probe);
        if (changed) {
            probe.setCollectionRevision(probe.getCollectionRevision() + 1);
            jdbc.update("UPDATE monitor_probe SET consume_shell_version=NULL WHERE id=?", probe.getId());
        }
        return configuration;
    }

    void requireUnshared(MonitorProbe probe) {
        long id = probe.getId();
        if (!"LEGACY".equals(probe.getTriggerMode())) throw conflict("MONITOR_CUTOVER_ACTIVE");
        if (exists("""
                SELECT id FROM monitor_probe_run WHERE probe_id=? AND evaluation_state IN ('PENDING','FAILED') LIMIT 1
                """, id) || exists("""
                SELECT d.id FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                JOIN monitor_delivery d ON d.subscription_id=s.id
                WHERE t.probe_id=? AND d.status IN ('PENDING','SENDING','FAILED','UNKNOWN') LIMIT 1
                """, id)) throw conflict("MONITOR_EVALUATION_PENDING");
        if (exists("SELECT id FROM monitor_trigger WHERE probe_id=? AND retired=FALSE LIMIT 1", id)
                || exists("""
                SELECT s.id FROM monitor_trigger t JOIN monitor_subscription s ON s.trigger_id=t.id
                WHERE t.probe_id=? AND s.retired=FALSE LIMIT 1
                """, id)
                || exists("""
                SELECT n.plan_id FROM ai_ops_network_probe n
                WHERE n.probe_id=? AND n.linked=TRUE AND NOT EXISTS (
                    SELECT 1 FROM ai_ops_native_monitor m WHERE m.plan_id=n.plan_id AND m.probe_id=n.probe_id
                      AND m.retired=FALSE) LIMIT 1
                """, id)) throw conflict("MONITOR_SOURCE_SHARED");
        if (!probe.isManaged() && (exists("""
                SELECT probe_id FROM ai_ops_rule_instance WHERE probe_id=? AND status<>'RETIRED' LIMIT 1
                """, id) || exists("""
                SELECT probe_id FROM ai_ops_native_monitor WHERE probe_id=? AND retired=FALSE LIMIT 1
                """, id))) throw conflict("MONITOR_SOURCE_SHARED");
        if (!probe.isManaged() && exists("""
                SELECT id FROM monitor_probe_run WHERE probe_id=? AND dispatch_state IN ('UNBOUND','BOUND','UNKNOWN','LEGACY')
                LIMIT 1
                """, id)) throw conflict("MONITOR_DISPATCH_PENDING");
    }

    private boolean exists(String sql, long id) {
        return !jdbc.queryForList(sql, Long.class, id).isEmpty();
    }

    private static BusinessException conflict(String code) {
        return new BusinessException(409, code);
    }
}
