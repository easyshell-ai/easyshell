package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.ClusterAgent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/** Owns membership writes and current parent reads. Never acquires user/session locks.
 * Lock order: cluster parent, then host ledgers in host-id order. */
@Service
public class ClusterMembershipService {
    private final JdbcTemplate jdbc;

    public ClusterMembershipService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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

    @Transactional
    public void addAgents(Long clusterId, List<String> agentIds) {
        long revision = requireParent(clusterId);
        boolean changed = false;
        for (String hostId : agentIds.stream().distinct().sorted().toList()) {
            // Do not invent host identities. Registration/retirement uses the same ledger lock.
            var live = jdbc.query("SELECT generation, active FROM host_identity WHERE agent_id = ? FOR UPDATE",
                    (rs, row) -> rs.getLong(1) > 0 && rs.getBoolean(2), hostId);
            if (live.size() != 1 || !live.get(0)) continue;
            var hosts = jdbc.query("SELECT id FROM agent WHERE id = ? FOR UPDATE", (rs, row) -> rs.getString(1), hostId);
            if (hosts.size() != 1) continue;
            var existing = jdbc.query("SELECT agent_id FROM cluster_agent WHERE cluster_id = ? AND agent_id = ? FOR UPDATE",
                    (rs, row) -> rs.getString(1), clusterId, hostId);
            if (!existing.isEmpty()) continue;
            jdbc.update("INSERT INTO cluster_agent(cluster_id, agent_id, created_at) VALUES(?,?,CURRENT_TIMESTAMP)", clusterId, hostId);
            changed = true;
        }
        if (changed) advance(clusterId, revision);
    }

    @Transactional
    public void removeAgent(Long clusterId, String hostId) {
        long revision = requireParent(clusterId);
        if (jdbc.update("DELETE FROM cluster_agent WHERE cluster_id = ? AND agent_id = ?", clusterId, hostId) > 0) {
            advance(clusterId, revision);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deleteMembers(Long clusterId) {
        long revision = requireParent(clusterId);
        if (jdbc.update("DELETE FROM cluster_agent WHERE cluster_id = ?", clusterId) > 0) advance(clusterId, revision);
    }

    private void advance(Long clusterId, long revision) {
        long next = Math.addExact(revision, 1);
        if (jdbc.update("UPDATE cluster SET membership_revision = ? WHERE id = ? AND membership_revision = ?",
                next, clusterId, revision) != 1) {
            throw new BusinessException(409, "Cluster membership changed");
        }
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
