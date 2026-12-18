package com.easyshell.server.service;

import com.easyshell.server.common.exception.ActiveTasksException;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import db.support.JdbcSchemaSupport;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.TreeMap;

/**
 * Platform-side host/agent retirement. Remote agent files are deliberately not touched.
 *
 * <p>Deletion keeps the retired identity ledger and SSH credentials (an IP is not proof of
 * host identity), while all Agent-scoped enrollment, key, config and runtime material is
 * removed in the same transaction.</p>
 */
@Service
public class HostLifecycleService {
    private static final int MAX_RELATION_ATTEMPTS = 5;

    private final AgentRepository agents;
    private final MetricSnapshotRepository metrics;
    private final HostIdentityService identities;
    private final UserRepository users;
    private final AuditLogService audit;
    private final JdbcTemplate jdbc;
    private final ClusterMembershipService clusterMemberships;
    private final ClusterCustomFieldService clusterCustomFields;
    private final HostTagMemberships tags;
    private final TransactionTemplate retirement;

    public HostLifecycleService(AgentRepository agents, MetricSnapshotRepository metrics, HostIdentityService identities,
                                UserRepository users, AuditLogService audit, JdbcTemplate jdbc,
                                ClusterMembershipService clusterMemberships, ClusterCustomFieldService clusterCustomFields,
                                HostTagMemberships tags, PlatformTransactionManager transactions) {
        this.agents = agents;
        this.metrics = metrics;
        this.identities = identities;
        this.users = users;
        this.audit = audit;
        this.jdbc = jdbc;
        this.clusterMemberships = clusterMemberships;
        this.clusterCustomFields = clusterCustomFields;
        this.tags = tags;
        this.retirement = new TransactionTemplate(transactions);
        retirement.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        retirement.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Agent removeHost(String agentId, Long actorId, String actorName) {
        return removeHost(agentId, actorId, actorName, false);
    }

    /**
     * @param force explicit confirmation that pending/running jobs should be abandoned
     *              from the platform's point of view; the jobs themselves are not deleted
     */
    public Agent removeHost(String agentId, Long actorId, String actorName, boolean force) {
        return retryRetirement(agentId, actorId, actorName, force, null, generation -> { });
    }

    /** The batch fence and receipt write share the retirement transaction and its lock order. */
    public void removeBatchHost(String agentId, Long actorId, String actorName,
                                java.util.function.LongConsumer reserveReceipt) {
        retryRetirement(agentId, actorId, actorName, false, null, reserveReceipt);
    }

    /** Retire only the generation targeted by the already authorized, claimed remote uninstall. */
    public void finalizeManagedUninstall(String attemptId, String agentId, Timestamp claimedAt) {
        retryRetirement(agentId, null, null, true, new UninstallClaim(attemptId, claimedAt), generation -> { });
    }

    private Agent retryRetirement(String agentId, Long actorId, String actorName, boolean force, UninstallClaim claim,
                                  java.util.function.LongConsumer reserveReceipt) {
        Long expected = null;
        for (int attempt = 0; attempt < MAX_RELATION_ATTEMPTS; attempt++) {
            Long expectedGeneration = expected;
            try {
                return retirement.execute(status -> retire(agentId, actorId, actorName, force, claim, expectedGeneration,
                        reserveReceipt));
            } catch (UnseenParent missed) {
                // The new parent might be held by a writer waiting for this identity. Release
                // every lock before acquiring the complete parent set in order in a fresh transaction.
                expected = missed.generation;
            }
        }
        throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Host cluster relationships changed during retirement");
    }

    private Agent retire(String agentId, Long actorId, String actorName, boolean force, UninstallClaim claim,
                          Long expectedGeneration, java.util.function.LongConsumer reserveReceipt) {
        if (claim == null) {
            var user = users.findById(actorId)
                    .filter(candidate -> Integer.valueOf(1).equals(candidate.getStatus()))
                    .orElseThrow(() -> new BusinessException(403, "Active user required"));
            if (actorName == null || actorName.isBlank()) actorName = user.getUsername();
            if (expectedGeneration == null) {
                expectedGeneration = identities.activeGeneration(agentId)
                        .orElseThrow(() -> new BusinessException(404, "Agent not found: " + agentId));
            }
        }
        var parents = new TreeMap<Long, Long>();
        for (Long clusterId : clusterMemberships.currentParents(agentId)) {
            clusterMemberships.lockRevision(clusterId).ifPresent(revision -> parents.put(clusterId, revision));
        }

        // Provision admission and publication of a new install link hold this same row.
        // Lock it before the identity, then lock the credential rows used by both queues.
        boolean managedSchema = tableExists("host_managed_install");
        if (managedSchema) jdbc.queryForList("SELECT id FROM host_provision_owner WHERE id=1 FOR UPDATE");
        var identity = identities.lock(agentId);
        if (claim == null && (!identity.active() || identity.generation() != expectedGeneration)) {
            throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Host identity changed during retirement");
        }
        UninstallAuthority uninstall = claim == null ? null : requireUninstallClaim(agentId, identity, claim);
        // READ COMMITTED sees memberships committed while the first parent read was in flight.
        // Do not use a locking range scan here: a writer can already hold a missing parent.
        var currentParents = clusterMemberships.currentParents(agentId);
        if (!parents.keySet().containsAll(currentParents)) throw new UnseenParent(identity.generation());

        boolean bootstrapSchema = tableExists("agent_bootstrap_session");
        var credentialIds = managedSchema ? lockIdleCredentials(agentId, bootstrapSchema) : List.<Long>of();
        if (bootstrapSchema && !jdbc.queryForList(
                "SELECT id FROM agent_bootstrap_session WHERE agent_id=? AND status='WAITING' AND expires_at>? FOR UPDATE",
                agentId, Timestamp.from(Instant.now())).isEmpty()) {
            throw BusinessException.coded(409, "LIFECYCLE_SESSION_ACTIVE");
        }
        Agent agent = agents.findById(agentId).orElse(null);
        if (agent == null && (claim == null || identity.active())) {
            throw new BusinessException(404, "Agent not found: " + agentId);
        }
        long activeJobs = agent == null ? 0 : activeJobs(agentId);
        if (activeJobs > 0 && !force) throw new ActiveTasksException(activeJobs);
        reserveReceipt.accept(identity.generation());

        for (Long clusterId : currentParents) {
            clusterCustomFields.deleteMember(clusterId, agentId);
            // The pin is a child of cluster_agent and is removed by the same delete.
            clusterMemberships.removeRetiredAgent(clusterId, parents.get(clusterId), agentId);
        }

        if (agent == null) {
            completeUninstallClaim(claim);
            return null;
        }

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

        tags.deleteRetiredHostTags(agentId);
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
        var credentialIds = associatedCredentials(agentId, bootstrapSchema);
        for (Long id : credentialIds) {
            var reservation = jdbc.queryForMap("SELECT active_attempt_id,lifecycle_session_id FROM host_credential WHERE id=? FOR UPDATE", id);
            if (reservation.get("active_attempt_id") != null) throw BusinessException.coded(409, "PROVISION_ALREADY_ACTIVE");
            if (reservation.get("lifecycle_session_id") != null) throw BusinessException.coded(409, "LIFECYCLE_SESSION_ACTIVE");
        }
        return credentialIds;
    }

    List<Long> associatedCredentials(String agentId, boolean bootstrapSchema) {
        var credentialIds = new java.util.TreeSet<>(jdbc.queryForList("SELECT credential_id FROM host_managed_install "
                + "WHERE agent_id=?", Long.class, agentId));
        // A fresh bound install can already have an identity before its install row exists.
        if (bootstrapSchema) credentialIds.addAll(jdbc.queryForList("SELECT c.id FROM host_credential c "
                + "JOIN agent_bootstrap_session s ON s.id=c.bootstrap_session_id WHERE s.agent_id=? "
                + "UNION SELECT c.id FROM host_credential c JOIN host_provision_attempt a ON a.id=c.active_attempt_id "
                + "JOIN agent_bootstrap_session s ON s.id=a.bootstrap_session_id WHERE s.agent_id=?", Long.class, agentId, agentId));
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
    private static final class UnseenParent extends RuntimeException {
        private final long generation;

        private UnseenParent(long generation) {
            this.generation = generation;
        }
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

    private void deleteIfTable(String table, String agentId) {
        Boolean exists = jdbc.execute((ConnectionCallback<Boolean>) connection ->
                JdbcSchemaSupport.tableExists(connection, table));
        if (Boolean.TRUE.equals(exists)) {
            jdbc.update("DELETE FROM " + table + " WHERE agent_id = ?", agentId);
        }
    }
}
