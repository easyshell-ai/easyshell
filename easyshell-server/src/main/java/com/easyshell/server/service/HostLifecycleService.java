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
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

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

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Agent removeHost(String agentId, Long actorId, String actorName) {
        return removeHost(agentId, actorId, actorName, false);
    }

    /**
     * @param force explicit confirmation that pending/running jobs should be abandoned
     *              from the platform's point of view; the jobs themselves are not deleted
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Agent removeHost(String agentId, Long actorId, String actorName, boolean force) {
        var user = users.findById(actorId)
                .filter(candidate -> Integer.valueOf(1).equals(candidate.getStatus()))
                .orElseThrow(() -> new BusinessException(403, "Active user required"));
        return removeHost(agentId, actorId, actorName == null || actorName.isBlank() ? user.getUsername() : actorName,
                force, null);
    }

    /** Retire only the generation targeted by the already authorized, claimed remote uninstall. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void finalizeManagedUninstall(String attemptId, String agentId, Timestamp claimedAt) {
        removeHost(agentId, null, null, true, new UninstallClaim(attemptId, claimedAt));
    }

    private Agent removeHost(String agentId, Long actorId, String actorName, boolean force, UninstallClaim claim) {
        // Remove cluster memberships before the identity lock. Cluster membership writes lock
        // the cluster parent and then the host ledger; taking the same order here prevents a
        // lock inversion with concurrent add/remove operations.
        if (claim == null && agents.findById(agentId).isEmpty()) {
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
        // Provision admission and publication of a new install link hold this same row.
        // Lock it before the identity, then lock the credential rows used by both queues.
        boolean managedSchema = tableExists("host_managed_install");
        if (managedSchema) jdbc.queryForList("SELECT id FROM host_provision_owner WHERE id=1 FOR UPDATE");
        var identity = identities.lock(agentId);
        UninstallAuthority uninstall = claim == null ? null : requireUninstallClaim(agentId, identity, claim);
        boolean bootstrapSchema = tableExists("agent_bootstrap_session");
        var credentialIds = managedSchema ? lockIdleCredentials(agentId, bootstrapSchema) : List.<Long>of();
        if (bootstrapSchema && !jdbc.queryForList(
                "SELECT id FROM agent_bootstrap_session WHERE agent_id=? AND status='WAITING' AND expires_at>? FOR UPDATE",
                agentId, Timestamp.from(Instant.now())).isEmpty()) {
            throw new BusinessException(409, "LIFECYCLE_SESSION_ACTIVE");
        }
        Agent agent = agents.findById(agentId).orElse(null);
        if (agent == null) {
            if (claim == null || identity.active()) throw new BusinessException(404, "Agent not found: " + agentId);
            completeUninstallClaim(claim);
            return null;
        }
        long activeJobs = activeJobs(agentId);
        if (activeJobs > 0 && !force) throw new ActiveTasksException(activeJobs);

        // Keep the connection record for audit, but archive it so the same target can be
        // added again. Remote agent files are still untouched by this platform-side path.
        for (Long credential : credentialIds) {
            jdbc.update("UPDATE host_credential SET archived_at=COALESCE(archived_at,CURRENT_TIMESTAMP(6)) "
                    + "WHERE id=?", credential);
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
        audit.logSync(uninstall == null ? actorId : uninstall.actorId(),
                uninstall == null ? actorName : uninstall.actorName(),
                "DELETE_HOST", "agent", agentId,
                force && activeJobs > 0 ? "Host record retired (forced)" : "Host record retired",
                null, "success");
        if (claim != null) completeUninstallClaim(claim);
        return agent;
    }

    private List<Long> lockIdleCredentials(String agentId, boolean bootstrapSchema) {
        // The owner lock fences provisioning writes. Discover IDs with current reads, then
        // lock only their credential rows; unindexed locking scans would lock unrelated hosts.
        var credentialIds = new java.util.TreeSet<>(jdbc.queryForList("SELECT credential_id FROM host_managed_install "
                + "WHERE agent_id=?", Long.class, agentId));
        // A fresh bound install can already have an identity before its install row exists.
        if (bootstrapSchema) credentialIds.addAll(jdbc.queryForList("SELECT c.id FROM host_credential c "
                + "JOIN agent_bootstrap_session s ON s.id=c.bootstrap_session_id WHERE s.agent_id=? "
                + "UNION SELECT c.id FROM host_credential c JOIN host_provision_attempt a ON a.id=c.active_attempt_id "
                + "JOIN agent_bootstrap_session s ON s.id=a.bootstrap_session_id WHERE s.agent_id=?", Long.class, agentId, agentId));
        for (Long id : credentialIds) {
            var reservation = jdbc.queryForMap("SELECT active_attempt_id,lifecycle_session_id FROM host_credential WHERE id=? FOR UPDATE", id);
            if (reservation.get("active_attempt_id") != null) throw new BusinessException(409, "PROVISION_ALREADY_ACTIVE");
            if (reservation.get("lifecycle_session_id") != null) throw new BusinessException(409, "LIFECYCLE_SESSION_ACTIVE");
        }
        return List.copyOf(credentialIds);
    }

    private UninstallAuthority requireUninstallClaim(String agentId, HostIdentityService.Identity identity, UninstallClaim claim) {
        var rows = jdbc.queryForList("SELECT a.initiated_by,a.actor_name,a.reconnect_generation FROM host_provision_attempt a "
                + "JOIN host_managed_install i ON i.id=a.managed_install_id AND i.credential_id=a.credential_id "
                + "JOIN host_credential c ON c.id=a.credential_id AND c.latest_attempt_id=a.id "
                + "WHERE a.id=? AND i.agent_id=? AND a.operation='UNINSTALL' AND a.status='UNINSTALLED' "
                + "AND a.finished_at IS NOT NULL AND a.finalize_state='PROCESSING' AND a.finalize_started_at=? "
                + "AND i.lifecycle='UNINSTALLED_RESIDUALS' AND c.archived_at IS NOT NULL "
                + "AND c.target_revision=a.target_revision AND i.target_revision=a.target_revision FOR UPDATE",
                claim.attemptId(), agentId, claim.claimedAt());
        if (rows.size() != 1 || !(rows.get(0).get("reconnect_generation") instanceof Number generation)
                || generation.longValue() != identity.generation()) {
            throw new BusinessException(409, "UNINSTALL_FINALIZATION_FENCED");
        }
        var row = rows.get(0);
        return new UninstallAuthority(((Number) row.get("initiated_by")).longValue(), (String) row.get("actor_name"));
    }

    private void completeUninstallClaim(UninstallClaim claim) {
        int updated = jdbc.update("UPDATE host_provision_attempt SET finalize_state='DONE',finalize_error=NULL,"
                        + "updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND finalize_state='PROCESSING' AND finalize_started_at=?",
                claim.attemptId(), claim.claimedAt());
        if (updated != 1) throw new BusinessException(409, "UNINSTALL_FINALIZATION_FENCED");
    }

    private record UninstallClaim(String attemptId, Timestamp claimedAt) { }
    private record UninstallAuthority(long actorId, String actorName) { }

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

    private void deleteIfTable(String table, String agentId) {
        Boolean exists = jdbc.execute((ConnectionCallback<Boolean>) connection ->
                JdbcSchemaSupport.tableExists(connection, table));
        if (Boolean.TRUE.equals(exists)) {
            jdbc.update("DELETE FROM " + table + " WHERE agent_id = ?", agentId);
        }
    }
}
