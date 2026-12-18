package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.service.ClusterService.FieldImpact;
import com.easyshell.server.service.ClusterService.ManualAction;
import com.easyshell.server.service.ClusterService.ManualTarget;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.easyshell.server.service.ClusterService.MAX_REVIEW_HOSTS;

/** Owns membership writes and current parent reads. Manual confirmations lock the parent,
 * sorted ledgers, the caller's actor, then agent rows, in that order. */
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
    public void verifyReviewedChange(long clusterId, long expectedRevision, Map<String, Long> hosts, boolean removing,
                                     Runnable lockActor) {
        var current = reviewedMembers(clusterId, expectedRevision);
        if (hosts.keySet().stream().anyMatch(id -> current.contains(id) != removing)) throw reviewedChangeConflict();
        lockReviewedLedgers(hosts);
        lockActor.run();
        reviewedAgents(hosts.keySet(), true);
        requireManual(clusterId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ManualTarget reviewManualTarget(long id, ManualAction action, List<String> selection) {
        return readTarget(id, action, selection, null, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void verifyReviewedTarget(ManualTarget target, Map<String, Long> hosts, Runnable lockActor) {
        if (hosts == null || lockActor == null) throw reviewedChangeConflict();
        var current = readTarget(target.id(), target.action(), target.selection(), hosts, lockActor);
        if (!target.equals(current)) throw reviewedChangeConflict();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<String> changeReviewedMembership(ManualTarget target, Map<String, Long> expectedGenerations,
                                                 Runnable lockActor, Runnable beforeWrite) {
        verifyReviewedTarget(target, expectedGenerations, lockActor);
        boolean adding = target.action() == ManualAction.ADD;
        var ids = target.changedIds();
        if (ids.isEmpty()) throw reviewedChangeConflict();
        beforeWrite.run();
        applyChanges(target.id(), target.revision(), adding ? ids : List.of(), adding ? List.of() : ids);
        return ids;
    }

    private ManualTarget readTarget(long id, ManualAction action, List<String> selection, Map<String, Long> expected,
                                    Runnable lockActor) {
        boolean invalidSelection = switch (action) {
            case ADD -> selection.isEmpty();
            case REMOVE -> selection.size() != 1;
            case DELETE, UPDATE -> !selection.isEmpty();
        };
        if (invalidSelection || selection.size() > MAX_REVIEW_HOSTS) throw BusinessException.coded(400, "HOST_SELECTION_INVALID");
        record Parent(String name, String description, long revision) {}
        var parents = jdbc.query("SELECT name,description,membership_revision FROM cluster WHERE id=? FOR UPDATE",
                (rs, row) -> new Parent(rs.getString(1), rs.getString(2), rs.getLong(3)), id);
        if (parents.size() != 1 || parents.get(0).revision() <= 0) throw reviewedChangeConflict();
        var parent = parents.get(0);
        var members = reviewedSelection(id, action, selection);
        var required = action == ManualAction.DELETE ? members : Set.copyOf(selection);
        if (expected != null) {
            if (!required.equals(expected.keySet())) throw reviewedChangeConflict();
            lockReviewedLedgers(expected);
            // Managed uninstall holds the actor while updating agent.lifecycle_state.
            lockActor.run();
        }
        var names = reviewedAgents(required, expected != null);
        requireManual(id);
        String hostname = null;
        FieldImpact impact = null;
        if (action == ManualAction.REMOVE) {
            String host = selection.get(0);
            if (!members.contains(host)) throw reviewedChangeConflict();
            hostname = names.get(host);
            impact = fieldImpact(id, members, host);
        } else if (action == ManualAction.DELETE) {
            impact = fieldImpact(id, members, null);
        }
        return new ManualTarget(id, parent.name(), parent.description(), parent.revision(), action, selection,
                members, hostname, impact);
    }

    private Map<String, String> reviewedAgents(Set<String> ids, boolean lock) {
        if (ids.isEmpty()) return Map.of();
        if (ids.size() > MAX_REVIEW_HOSTS) throw reviewedChangeConflict();
        var names = new java.util.HashMap<String, String>();
        String sql = "SELECT id,hostname FROM agent WHERE id IN (" + String.join(",", Collections.nCopies(ids.size(), "?"))
                + ") AND (lifecycle_state IS NULL OR lifecycle_state <> 'DELETING')" + (lock ? " FOR UPDATE" : "");
        jdbc.query(sql, rs -> {
            String id = rs.getString(1);
            if (!ids.contains(id) || names.containsKey(id)) throw reviewedChangeConflict();
            names.put(id, rs.getString(2));
        }, ids.toArray());
        if (!names.keySet().equals(ids)) throw reviewedChangeConflict();
        return names;
    }

    private Set<String> reviewedSelection(long id, ManualAction action, List<String> selection) {
        if (action == ManualAction.UPDATE) return Set.of();
        var args = new ArrayList<Object>();
        args.add(id);
        String query = "SELECT agent_id FROM cluster_agent WHERE cluster_id=?";
        if (action != ManualAction.DELETE) {
            query += " AND agent_id IN (" + String.join(",", Collections.nCopies(selection.size(), "?")) + ")";
            args.addAll(selection);
        }
        args.add(MAX_REVIEW_HOSTS + 1);
        var rows = jdbc.queryForList(query + " LIMIT ? FOR UPDATE", String.class, args.toArray());
        if (rows.size() > MAX_REVIEW_HOSTS) throw BusinessException.coded(400, "HOST_SELECTION_INVALID");
        if (action != ManualAction.DELETE && !Set.copyOf(selection).containsAll(rows)) throw reviewedChangeConflict();
        return Set.copyOf(rows);
    }

    // Read the rows the DELETE statements will actually affect, including raw JSON, without a lossy VO projection.
    private FieldImpact fieldImpact(long id, Set<String> members, String host) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
        var fields = new HashSet<Long>();
        jdbc.query("""
                SELECT id,label,field_type,options_json,required,sort_order,created_at FROM cluster_custom_field
                 WHERE cluster_id=? ORDER BY id LIMIT 31 FOR UPDATE
                """, rs -> {
            if (!fields.add(rs.getLong(1)) || fields.size() > 30) throw reviewedChangeConflict();
            hashRow(digest, rs, 7);
        }, id);
        String where = " FROM cluster_agent_field WHERE cluster_id=?" + (host == null ? "" : " AND agent_id=?");
        Object[] args = host == null ? new Object[]{id} : new Object[]{id, host};
        // The parent serializes field writers. Bound both row count and payload before the driver buffers TEXT.
        int limit = fields.size() * members.size();
        var count = jdbc.queryForObject("SELECT COUNT(*),COALESCE(SUM(OCTET_LENGTH(value_json)),0)" + where,
                (rs, row) -> {
                    if (rs.getLong(1) > limit || rs.getLong(2) > 32L * 1024 * 1024) throw reviewedChangeConflict();
                    return rs.getInt(1);
                }, args);
        int[] seen = {0};
        jdbc.query("SELECT agent_id,field_id,value_json,updated_at" + where + " ORDER BY agent_id,field_id FOR UPDATE", rs -> {
            if (!members.contains(rs.getString(1)) || !fields.contains(rs.getLong(2))) throw reviewedChangeConflict();
            hashRow(digest, rs, 4);
            seen[0]++;
        }, args);
        if (count == null || count != seen[0]) throw reviewedChangeConflict();
        return new FieldImpact(host == null ? fields.size() : 0, count, HexFormat.of().formatHex(digest.digest()));
    }

    private static void hashRow(MessageDigest digest, java.sql.ResultSet rs, int columns) throws java.sql.SQLException {
        digest.update((byte) columns);
        for (int i = 1; i <= columns; i++) {
            String text = rs.getString(i);
            byte[] bytes = text == null ? null : text.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(bytes == null ? -1 : bytes.length).array());
            if (bytes != null) digest.update(bytes);
        }
    }

    private Set<String> reviewedMembers(long clusterId, long expectedRevision) {
        var snapshot = snapshot(clusterId).orElseThrow(() -> new BusinessException(404, "Cluster not found"));
        if (snapshot.revision() != expectedRevision) throw reviewedChangeConflict();
        return snapshot.members().stream().map(ClusterAgent::getAgentId)
                .collect(java.util.stream.Collectors.toSet());
    }

    private void lockReviewedLedgers(Map<String, Long> hosts) {
        for (String hostId : hosts.keySet().stream().sorted().toList()) {
            long generation = lockActiveGeneration(hostId);
            if (generation <= 0 || !Long.valueOf(generation).equals(hosts.get(hostId))) throw reviewedChangeConflict();
        }
    }

    // Compare both stored keys in Java: a case- or padding-insensitive SQL match is not identity.
    private long lockActiveGeneration(String hostId) {
        var live = jdbc.query("SELECT agent_id, generation, active FROM host_identity WHERE agent_id = ? FOR UPDATE",
                (rs, row) -> hostId.equals(rs.getString(1)) && rs.getBoolean(3) ? rs.getLong(2) : 0L, hostId);
        return live.size() == 1 ? live.get(0) : 0;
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
            long generation = lockActiveGeneration(hostId);
            if (expectedGenerations != null && generation != expectedGenerations.get(hostId)) {
                candidateChanged = true;
                continue;
            }
            if (generation > 0) eligible.add(hostId);
        }
        if (expectedGenerations != null) {
            for (int start = 0; start < eligible.size(); start += MAX_REVIEW_HOSTS) {
                int end = Math.min(eligible.size(), start + MAX_REVIEW_HOSTS);
                reviewedAgents(Set.copyOf(eligible.subList(start, end)), true);
            }
        } else {
            eligible.removeIf(id -> !jdbc.queryForList("SELECT id FROM agent WHERE id = ? FOR UPDATE", String.class, id)
                    .equals(List.of(id)));
        }
        // In RR a missing rule row can take a gap lock. Finish all identity locking before it.
        requireManual(clusterId);
        if (candidateChanged) {
            throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Selected host identity changed");
        }
        var added = eligible.stream().filter(id -> !lockExactMember(clusterId, id)).toList();
        applyChanges(clusterId, revision, added, List.of());
        return added;
    }

    @Transactional
    public void removeAgent(Long clusterId, String hostId) {
        long revision = requireParent(clusterId);
        requireManual(clusterId);
        if (lockExactMember(clusterId, hostId)) applyChanges(clusterId, revision, List.of(), List.of(hostId));
    }

    private boolean lockExactMember(Long clusterId, String hostId) {
        var existing = jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id = ? AND agent_id = ? FOR UPDATE",
                String.class, clusterId, hostId);
        if (!existing.isEmpty() && !existing.equals(List.of(hostId))) throw reviewedChangeConflict();
        return !existing.isEmpty();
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
