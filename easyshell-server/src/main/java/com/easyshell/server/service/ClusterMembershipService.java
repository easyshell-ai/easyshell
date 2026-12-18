package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.ClusterAgent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Owns membership writes and current parent reads. Never acquires user/session locks.
 * Lock order: cluster parent, then host ledgers in host-id order. */
@Service
public class ClusterMembershipService {
    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    public record MembershipChanged(long clusterId, long revision) {}

    public ClusterMembershipService(JdbcTemplate jdbc) {
        this(jdbc, event -> {});
    }

    @Autowired
    public ClusterMembershipService(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Long> lockRevision(Long clusterId) {
        var revisions = jdbc.query("SELECT membership_revision FROM cluster WHERE id = ? FOR UPDATE",
                (rs, row) -> rs.getLong(1), clusterId);
        if (revisions.isEmpty()) return Optional.empty();
        if (revisions.size() != 1 || revisions.get(0) <= 0) {
            throw new BusinessException(409, "Invalid cluster membership revision");
        }
        return Optional.of(revisions.get(0));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public long requireParent(Long clusterId) {
        return lockRevision(clusterId).orElseThrow(() -> new BusinessException(404, "Cluster not found"));
    }

    /** Caller holds the parent; use a current read even in a previously opened RR snapshot. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireManual(Long clusterId) {
        if (!jdbc.queryForList("SELECT cluster_id FROM cluster_rule_current WHERE cluster_id = ? FOR UPDATE",
                Long.class, clusterId).isEmpty()) {
            throw new BusinessException(409, "RULE_MEMBER_REQUIRES_PIN",
                    "Rule cluster members must be managed through the rule and pin actions");
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Snapshot> snapshot(Long clusterId) {
        // Both reads must be current reads even when a caller already established an RR snapshot.
        // JDBC mapping avoids returning a stale managed membership from the JPA first-level cache.
        return lockRevision(clusterId).map(revision -> new Snapshot(revision, jdbc.query(
                "SELECT cluster_id, agent_id FROM cluster_agent WHERE cluster_id = ? ORDER BY agent_id FOR UPDATE",
                (rs, row) -> {
                    var member = new ClusterAgent();
                    member.setClusterId(rs.getLong(1));
                    member.setAgentId(rs.getString(2));
                    return member;
                }, clusterId)));
    }

    /** Validates a fixed manual membership edit before any member or field is written. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void verifyReviewedChange(long clusterId, long expectedRevision, Map<String, Long> hosts, boolean removing) {
        var snapshot = snapshot(clusterId).orElseThrow(() -> new BusinessException(404, "Cluster not found"));
        if (snapshot.revision() != expectedRevision) throw reviewedChangeConflict();
        var current = snapshot.members().stream().map(ClusterAgent::getAgentId)
                .collect(java.util.stream.Collectors.toSet());
        for (String hostId : hosts.keySet().stream().sorted().toList()) {
            if (current.contains(hostId) != removing) throw reviewedChangeConflict();
            var generation = jdbc.query("""
                    SELECT generation FROM host_identity
                     WHERE agent_id = ? AND active = TRUE FOR UPDATE
                    """, (rs, row) -> rs.getLong(1), hostId);
            if (generation.size() != 1 || !generation.get(0).equals(hosts.get(hostId))
                    || jdbc.queryForList("""
                            SELECT id FROM agent
                             WHERE id = ? AND (lifecycle_state IS NULL OR lifecycle_state <> 'DELETING') FOR UPDATE
                            """, String.class, hostId).isEmpty()) {
                throw reviewedChangeConflict();
            }
        }
        requireManual(clusterId);
    }

    private static BusinessException reviewedChangeConflict() {
        return new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "The reviewed membership or host identity changed");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Long> lockVisibleGenerations(Collection<String> hosts) {
        var generations = new java.util.LinkedHashMap<String, Long>();
        for (String id : hosts.stream().distinct().sorted().toList()) {
            jdbc.query("""
                    SELECT generation FROM host_identity WHERE agent_id = ? AND active = TRUE FOR UPDATE
                    """, (rs, row) -> rs.getLong(1), id).stream().findFirst()
                    .ifPresent(generation -> generations.put(id, generation));
        }
        return generations;
    }

    @Transactional
    public List<String> addAgents(Long clusterId, List<String> agentIds) {
        return addAgents(clusterId, agentIds, null);
    }

    @Transactional
    public List<String> addAgents(Long clusterId, List<String> agentIds, Map<String, Long> expectedGenerations) {
        if (expectedGenerations != null && (!expectedGenerations.keySet().equals(new HashSet<>(agentIds))
                || expectedGenerations.values().stream().anyMatch(generation -> generation == null || generation <= 0))) {
            throw new BusinessException(400, "Each selected host requires its preview generation");
        }
        long revision = requireParent(clusterId);
        var eligible = new ArrayList<String>();
        boolean candidateChanged = false;
        for (String hostId : agentIds.stream().distinct().sorted().toList()) {
            // Do not invent host identities. Registration/retirement uses the same ledger lock.
            var live = jdbc.query("SELECT generation, active FROM host_identity WHERE agent_id = ? FOR UPDATE",
                    (rs, row) -> rs.getBoolean(2) ? rs.getLong(1) : 0L, hostId);
            long generation = live.size() == 1 ? live.get(0) : 0;
            if (expectedGenerations != null && generation != expectedGenerations.get(hostId)) {
                candidateChanged = true;
                continue;
            }
            if (generation <= 0) continue;
            var hosts = jdbc.query("SELECT id FROM agent WHERE id = ? FOR UPDATE", (rs, row) -> rs.getString(1), hostId);
            if (hosts.size() == 1) eligible.add(hostId);
        }
        // In RR a missing rule row can take a gap lock. Finish all identity locking before it.
        requireManual(clusterId);
        if (candidateChanged) {
            throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Selected host identity changed");
        }
        var added = new ArrayList<String>();
        for (String hostId : eligible) {
            var existing = jdbc.query("SELECT agent_id FROM cluster_agent WHERE cluster_id = ? AND agent_id = ? FOR UPDATE",
                    (rs, row) -> rs.getString(1), clusterId, hostId);
            if (!existing.isEmpty()) continue;
            insertMember(clusterId, hostId);
            added.add(hostId);
        }
        if (!added.isEmpty()) advance(clusterId, revision);
        return List.copyOf(added);
    }

    @Transactional
    public void removeAgent(Long clusterId, String hostId) {
        long revision = requireParent(clusterId);
        requireManual(clusterId);
        applyChanges(clusterId, revision, List.of(), List.of(hostId));
    }

    /** Non-locking discovery; retirement rechecks at READ COMMITTED after locking the identity. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true)
    public List<Long> currentParents(String hostId) {
        return jdbc.queryForList("""
                SELECT cluster_id FROM cluster_agent WHERE agent_id = ?
                UNION
                SELECT cluster_id FROM cluster_agent_field WHERE agent_id = ?
                ORDER BY cluster_id
                """, Long.class, hostId, hostId);
    }

    /** Lifecycle cleanup only. The caller already holds the parent and the retiring identity. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void removeRetiredAgent(Long clusterId, long revision, String hostId) {
        applyChanges(clusterId, revision, List.of(), List.of(hostId));
    }

    /** Apply the reconciled diff while the rule writer holds the parent and all relevant identities. */
    @Transactional(propagation = Propagation.MANDATORY)
    public long applyRuleChanges(long clusterId, long revision, Collection<String> add, Collection<String> remove) {
        return applyChanges(clusterId, revision, add, remove);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deleteMembers(Long clusterId) {
        long revision = requireParent(clusterId);
        if (jdbc.update("DELETE FROM cluster_agent WHERE cluster_id = ?", clusterId) > 0) advance(clusterId, revision);
    }

    private long applyChanges(long clusterId, long revision, Collection<String> add, Collection<String> remove) {
        boolean changed = !add.isEmpty();
        for (String hostId : remove) {
            int removed = jdbc.update("DELETE FROM cluster_agent WHERE cluster_id = ? AND agent_id = ?", clusterId, hostId);
            changed |= removed > 0;
        }
        for (String hostId : add) insertMember(clusterId, hostId);
        return changed ? advance(clusterId, revision) : revision;
    }

    private void insertMember(long clusterId, String hostId) {
        jdbc.update("INSERT INTO cluster_agent(cluster_id, agent_id, created_at) VALUES(?,?,CURRENT_TIMESTAMP(6))", clusterId, hostId);
    }

    private long advance(Long clusterId, long revision) {
        long next = Math.addExact(revision, 1);
        if (jdbc.update("UPDATE cluster SET membership_revision = ? WHERE id = ? AND membership_revision = ?",
                next, clusterId, revision) != 1) {
            throw new BusinessException(409, "Cluster membership changed");
        }
        events.publishEvent(new MembershipChanged(clusterId, next));
        return next;
    }

    public record Snapshot(long revision, List<ClusterAgent> members) {
        public Snapshot { members = copyMembers(members); }

        @Override
        public List<ClusterAgent> members() { return copyMembers(members); }

        private static List<ClusterAgent> copyMembers(List<ClusterAgent> members) {
            return members.stream().map(member -> {
                var copy = new ClusterAgent();
                copy.setClusterId(member.getClusterId());
                copy.setAgentId(member.getAgentId());
                copy.setCreatedAt(member.getCreatedAt());
                return copy;
            }).toList();
        }
    }
}
