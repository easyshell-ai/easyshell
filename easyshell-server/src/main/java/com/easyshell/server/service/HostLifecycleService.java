package com.easyshell.server.service;

import com.easyshell.server.common.exception.ActiveTasksException;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import db.support.JdbcSchemaSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Platform-side host/agent retirement. Remote agent files are deliberately not touched.
 *
 * <p>Deletion keeps the retired identity ledger and SSH credentials (an IP is not proof of
 * host identity), while all Agent-scoped enrollment, key, config and runtime material is
 * removed in the same transaction.</p>
 */
@Service
@RequiredArgsConstructor
public class HostLifecycleService {
    private final AgentRepository agents;
    private final AgentTagRepository agentTags;
    private final MetricSnapshotRepository metrics;
    private final HostIdentityService identities;
    private final UserRepository users;
    private final AuditLogService audit;
    private final JdbcTemplate jdbc;
    @Autowired(required = false) private ClusterMembershipService clusterMemberships;
    @Autowired(required = false) private ClusterCustomFieldService clusterCustomFields;

    @Transactional
    public Agent removeHost(String agentId, Long actorId, String actorName) {
        return removeHost(agentId, actorId, actorName, false);
    }

    /**
     * @param force explicit confirmation that pending/running jobs should be abandoned
     *              from the platform's point of view; the jobs themselves are not deleted
     */
    @Transactional
    public Agent removeHost(String agentId, Long actorId, String actorName, boolean force) {
        var user = users.findById(actorId)
                .filter(candidate -> Integer.valueOf(1).equals(candidate.getStatus()))
                .orElseThrow(() -> new BusinessException(403, "Active user required"));
        // Remove cluster memberships before the identity lock. Cluster membership writes lock
        // the cluster parent and then the host ledger; taking the same order here prevents a
        // lock inversion with concurrent add/remove operations.
        if (agents.findById(agentId).isEmpty()) {
            throw new BusinessException(404, "Agent not found: " + agentId);
        }
        java.util.List<Long> clusterIds;
        try {
            clusterIds = jdbc.query("SELECT cluster_id FROM cluster_agent WHERE agent_id=? ORDER BY cluster_id",
                    (rs, row) -> rs.getLong(1), agentId);
        } catch (RuntimeException unavailable) {
            // Older/test schemas may not include cluster tables; retirement must still work.
            clusterIds = java.util.List.of();
        }
        if (clusterIds != null && clusterMemberships != null) {
            for (Long clusterId : clusterIds) clusterMemberships.removeAgent(clusterId, agentId);
        }
        if (clusterIds != null && clusterCustomFields != null) {
            for (Long clusterId : clusterIds) clusterCustomFields.deleteMember(clusterId, agentId);
        }
        var identity = identities.lock(agentId);
        Agent agent = agents.findById(agentId)
                .orElseThrow(() -> new BusinessException(404, "Agent not found: " + agentId));
        long activeJobs = activeJobs(agentId);
        if (activeJobs > 0 && !force) throw new ActiveTasksException(activeJobs);

        // Keep the connection record for audit, but archive it so the same target can be
        // added again. Remote agent files are still untouched by this platform-side path.
        if (tableExists("host_managed_install") && tableHasColumn("host_credential", "archived_at")) {
            jdbc.update("UPDATE host_credential SET archived_at=COALESCE(archived_at,CURRENT_TIMESTAMP(6)) "
                    + "WHERE id IN (SELECT credential_id FROM host_managed_install WHERE agent_id=?)", agentId);
        }

        // Agent-scoped credentials and pending lifecycle state are useless after retirement.
        jdbc.update("DELETE FROM agent_bound_key WHERE agent_id = ?", agentId);
        jdbc.update("DELETE FROM agent_key_challenge WHERE agent_id = ?", agentId);
        jdbc.update("DELETE FROM agent_enrollment_token WHERE agent_id = ?", agentId);
        // These tables belong to the parallel lifecycle lane; older deployments may not have
        // applied it yet, so presence is checked instead of failing the whole retirement.
        deleteIfTable("agent_config_override", agentId);
        deleteIfTable("agent_bootstrap_session", agentId);
        jdbc.update("UPDATE agent SET runtime_json = NULL, runtime_updated_at = NULL WHERE id = ?", agentId);

        agentTags.findByAgentId(agentId).forEach(agentTags::delete);
        metrics.deleteByAgentId(agentId);
        agents.deleteById(agentId);
        // Ledger is retained forever; active=0 blocks old credentials/registrations.
        identities.retire(identity);
        audit.logSync(actorId, actorName == null || actorName.isBlank() ? user.getUsername() : actorName,
                "DELETE_HOST", "agent", agentId,
                force && activeJobs > 0 ? "Host record retired (forced)" : "Host record retired",
                null, "success");
        return agent;
    }

    public long activeJobs(String agentId) {
        Number count = jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE agent_id = ? AND status IN (0,1)",
                Number.class, agentId);
        return count == null ? 0 : count.longValue();
    }

    private boolean tableExists(String table) {
        Boolean exists = jdbc.execute((ConnectionCallback<Boolean>) connection ->
                JdbcSchemaSupport.tableExists(connection, table));
        return Boolean.TRUE.equals(exists);
    }

    private boolean tableHasColumn(String table, String column) {
        return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection -> {
            try (var result = connection.getMetaData().getColumns(null, null, table, column)) {
                return result.next();
            } catch (java.sql.SQLException failure) {
                return false;
            }
        }));
    }

    private void deleteIfTable(String table, String agentId) {
        Boolean exists = jdbc.execute((ConnectionCallback<Boolean>) connection ->
                JdbcSchemaSupport.tableExists(connection, table));
        if (Boolean.TRUE.equals(exists)) {
            jdbc.update("DELETE FROM " + table + " WHERE agent_id = ?", agentId);
        }
    }
}
