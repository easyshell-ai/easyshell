package com.easyshell.server.service.classification;

import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostAclService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.easyshell.server.service.classification.RuleModels.*;

/** Queue writes join the worker's short transaction and serialize on the existing cluster parent. */
@Repository
class RuleRefreshQueue {
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Duration APPLY_LEASE = Duration.ofMinutes(2);
    private static final Duration PROBE_WINDOW = Duration.ofMinutes(5);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(2);

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ClusterMembershipService parents;
    private final RuleRepository rules;
    private final HostAclService acl;

    RuleRefreshQueue(JdbcTemplate jdbc, ClusterMembershipService parents, RuleRepository rules, HostAclService acl) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.parents = parents;
        this.rules = rules;
        this.acl = acl;
    }

    List<Long> due(Instant now, int limit) {
        return jdbc.queryForList("""
                SELECT cluster_id FROM cluster_rule_current
                WHERE status='ENABLED' AND next_refresh_at<=?
                ORDER BY next_refresh_at,cluster_id LIMIT ?
                """, Long.class, at(now), limit);
    }

    void schedule(long clusterId) {
        if (parents.lockRevision(clusterId).isEmpty()) return;
        var current = rules.findCurrent(clusterId);
        Instant now = now();
        if (current == null || current.status() != RuleStatus.ENABLED || current.nextRefreshAt() == null
                || current.nextRefreshAt().isAfter(now)) return;

        Instant slot = current.nextRefreshAt();
        var version = rules.findVersion(clusterId, current.ruleVersion());
        Instant next = RuleSchedule.nextAfter(version.schedule(), now);
        var active = rules.activeBatch(clusterId, current.ruleVersion(), current.pauseEpoch());

        // A restart can cover many missed slots. Advance from the current time in the same
        // transaction as the one catch-up batch; an already open batch covers this occurrence.
        if (active == null) {
            if (!executorActive(current.executorId())) {
                needsAttention(current, "RULE_EXECUTOR_UNAVAILABLE");
                return;
            }
            if (jdbc.queryForList("SELECT id FROM cluster_rule_batch WHERE cluster_id=? AND scheduled_for=?",
                    Long.class, clusterId, at(slot)).isEmpty()) {
                rules.insertBatch(clusterId, current.ruleVersion(), current.pauseEpoch(), current.executorId(),
                        Trigger.SCHEDULE, now, slot, null, null);
            }
        }
        rules.updateCurrent(new Current(clusterId, current.ruleVersion(), current.executorId(), RuleStatus.ENABLED,
                current.reason(), current.pauseEpoch(), next));
    }

    List<BatchKey> ready(Instant now, int limit) {
        return jdbc.query("""
                SELECT b.cluster_id,b.id FROM cluster_rule_batch b
                JOIN cluster_rule_current c ON c.cluster_id=b.cluster_id
                    AND c.rule_version=b.rule_version AND c.pause_epoch=b.pause_epoch AND c.executor_id=b.executor_id
                WHERE c.status='ENABLED' AND b.status IN ('QUEUED','SYNCING','APPLYING')
                    AND (b.lease_until IS NULL OR b.lease_until<=?)
                ORDER BY COALESCE(b.lease_until,b.queued_at),b.id LIMIT ?
                """, (rs, row) -> new BatchKey(rs.getLong(1), rs.getLong(2)), at(now), limit);
    }

    Batch claim(BatchKey key) {
        if (parents.lockRevision(key.clusterId()).isEmpty()) return null;
        var current = rules.findCurrent(key.clusterId());
        var batch = rules.findBatch(key.clusterId(), key.id());
        Instant now = now();
        if (!matches(current, batch) || !open(batch.status())
                || batch.leaseUntil() != null && batch.leaseUntil().isAfter(now)) return null;
        if (!executorActive(current.executorId())) {
            writeFinished(batch, "RULE_EXECUTOR_UNAVAILABLE", now);
            needsAttention(current, "RULE_EXECUTOR_UNAVAILABLE");
            return null;
        }

        boolean first = batch.status() == BatchStatus.QUEUED;
        var phase = first ? BatchStatus.SYNCING : batch.status();
        Instant deadline = first ? now.plus(PROBE_WINDOW) : batch.deadlineAt();
        if (first) {
            var authorized = acl.requireActiveAgentIds(current.executorId());
            if (authorized.size() > RulePreviewBasis.MAX_HOSTS) {
                writeFinished(batch, "RULE_SCOPE_TOO_LARGE", now);
                needsAttention(current, "RULE_SCOPE_TOO_LARGE");
                return null;
            }
            freezeTargets(batch, authorized);
        }
        jdbc.update("""
                UPDATE cluster_rule_batch SET status=?,lease_token=?,lease_until=?,deadline_at=?
                WHERE cluster_id=? AND id=?
                """, phase.name(), UUID.randomUUID().toString(), at(now.plus(leaseFor(phase))), at(deadline),
                batch.clusterId(), batch.id());
        return rules.findBatch(batch.clusterId(), batch.id());
    }

    /** A consistent roster/pin and live-identity snapshot; only the first claim can create it. */
    private void freezeTargets(Batch batch, Set<String> authorized) {
        if (authorized.isEmpty()) return;
        named.update("""
                INSERT INTO cluster_rule_batch_target (batch_id,agent_id,generation,hostname,member_before,pinned)
                SELECT :batchId,i.agent_id,i.generation,a.hostname,
                    CASE WHEN m.agent_id IS NULL THEN FALSE ELSE TRUE END,
                    CASE WHEN p.agent_id IS NULL THEN FALSE ELSE TRUE END
                FROM host_identity i JOIN agent a ON a.id=i.agent_id
                LEFT JOIN cluster_agent m ON m.cluster_id=:clusterId AND m.agent_id=i.agent_id
                LEFT JOIN cluster_rule_pin p ON p.cluster_id=:clusterId AND p.agent_id=i.agent_id
                WHERE i.active=1 AND i.generation>0 AND i.agent_id IN (:authorized)
                """, Map.of("batchId", batch.id(), "clusterId", batch.clusterId(), "authorized", authorized));
    }

    /** Lock the parent before trusting any discovery hint or renewing a previous worker's token. */
    Batch fenced(Batch lease) {
        if (lease.leaseToken() == null || parents.lockRevision(lease.clusterId()).isEmpty()) return null;
        var current = rules.findCurrent(lease.clusterId());
        var batch = rules.findBatch(lease.clusterId(), lease.id());
        if (!matches(current, batch) || batch.status() != lease.status()
                || !lease.leaseToken().equals(batch.leaseToken()) || batch.leaseUntil() == null
                || !batch.leaseUntil().isAfter(now())) return null;
        return batch;
    }

    void yield(Batch lease) {
        var batch = fenced(lease);
        if (batch == null) return;
        jdbc.update("""
                UPDATE cluster_rule_batch SET lease_token=NULL,lease_until=? WHERE id=?
                """, at(now().plus(RETRY_DELAY)), batch.id());
    }

    void fail(Batch lease, String reason, boolean needsAttention) {
        var batch = fenced(lease);
        if (batch == null) return;
        writeFinished(batch, reason, now());
        if (needsAttention) needsAttention(rules.findCurrent(batch.clusterId()), reason);
    }

    private void writeFinished(Batch batch, String reason, Instant now) {
        jdbc.update("""
                UPDATE cluster_rule_batch SET status='FAILED',reason=?,finished_at=?,lease_token=NULL,lease_until=NULL
                WHERE id=?
                """, reason, at(now), batch.id());
    }

    private void needsAttention(Current current, String reason) {
        rules.updateCurrent(new Current(current.clusterId(), current.ruleVersion(), current.executorId(),
                RuleStatus.NEEDS_ATTENTION, reason, Math.addExact(current.pauseEpoch(), 1), null));
    }

    boolean executorActive(long executor) {
        return jdbc.queryForList("SELECT status FROM sys_user WHERE id=? FOR UPDATE NOWAIT", Integer.class, executor)
                .equals(List.of(1));
    }

    boolean lockCurrentTargetIdentity(Target target) {
        return jdbc.queryForList("""
                SELECT i.generation FROM host_identity i
                WHERE i.agent_id=? AND i.active=1
                    AND EXISTS (SELECT 1 FROM agent a WHERE a.id=i.agent_id)
                FOR UPDATE NOWAIT
                """, Long.class, target.agentId()).equals(List.of(target.generation()));
    }

    boolean tagsExist(Set<Long> ids) {
        if (ids.isEmpty()) return true;
        return named.queryForList("SELECT id FROM tag WHERE id IN (:ids)", Map.of("ids", ids), Long.class).size()
                == ids.size();
    }

    Set<Long> hostTags(String agentId, Set<Long> relevant) {
        if (relevant.isEmpty()) return Set.of();
        return new HashSet<>(named.queryForList("""
                SELECT at.tag_id FROM agent_tag at JOIN tag t ON t.id=at.tag_id
                WHERE at.agent_id=:agentId AND at.tag_id IN (:ids)
                """, Map.of("agentId", agentId, "ids", relevant), Long.class));
    }

    Collection<String> hostTagNames(String agentId) {
        return RuleTagNames.read(named, Set.of(agentId), false).stream().map(RuleTagNames.Link::name).toList();
    }

    List<String> unboundTargets(Batch batch, int limit) {
        return jdbc.queryForList("""
                SELECT agent_id FROM cluster_rule_batch_target
                WHERE batch_id=? AND decision IS NULL AND run_id IS NULL
                ORDER BY CASE WHEN deferred_at IS NULL THEN 0 ELSE 1 END,deferred_at,agent_id LIMIT ?
                """, String.class, batch.id(), limit);
    }

    List<BoundTarget> readyReceipts(Batch batch, Instant now, int limit) {
        var zone = ZoneId.systemDefault();
        // Receipt metadata is only a readiness hint. The facts service authenticates and
        // enforces both cutoffs before any output can be read as a fact.
        return jdbc.query("""
                SELECT t.agent_id,t.generation,t.run_id FROM cluster_rule_batch_target t
                JOIN host_facts_run r ON r.id=t.run_id
                LEFT JOIN job_send_attempt a ON a.job_id=r.job_id AND a.state='RESULT'
                    AND a.finished_at>=? AND a.finished_at<=? AND a.finished_at<=r.deadline_at
                WHERE t.batch_id=? AND t.decision IS NULL
                    AND (r.status IN ('COMPLETED','FAILED') OR r.reason='DEADLINE_EXPIRED'
                         OR r.deadline_at<=? OR ?=1 OR a.job_id IS NOT NULL)
                ORDER BY CASE WHEN a.job_id IS NULL THEN 1 ELSE 0 END,
                         CASE WHEN t.deferred_at IS NULL THEN 0 ELSE 1 END,t.deferred_at,t.agent_id LIMIT ?
                """, (rs, row) -> new BoundTarget(rs.getString(1), rs.getLong(2), rs.getLong(3)),
                LocalDateTime.ofInstant(batch.queuedAt(), zone), LocalDateTime.ofInstant(batch.deadlineAt(), zone),
                batch.id(), LocalDateTime.ofInstant(now, zone), batch.deadlineAt().isAfter(now) ? 0 : 1, limit);
    }

    Target target(long batchId, String agentId) {
        var rows = jdbc.query("SELECT * FROM cluster_rule_batch_target WHERE batch_id=? AND agent_id=? AND decision IS NULL",
                RuleRefreshQueue::readTarget, batchId, agentId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    void bind(Target target, long runId) {
        int changed = jdbc.update("""
                UPDATE cluster_rule_batch_target SET run_id=?,deferred_at=NULL
                WHERE batch_id=? AND agent_id=? AND generation=? AND run_id IS NULL AND decision IS NULL
                """, runId, target.batchId(), target.agentId(), target.generation());
        // Throwing rolls back the probe and its Task/Job association before any after-commit send.
        if (changed != 1) throw new IllegalStateException("Rule refresh target binding changed");
    }

    void record(Target target, Evidence evidence, Impact impact, String evidenceJson) {
        jdbc.update("""
                UPDATE cluster_rule_batch_target
                SET decision=?,impact=?,reason=?,source=?,observed_at=?,evidence_json=?,deferred_at=NULL
                WHERE batch_id=? AND agent_id=? AND generation=? AND decision IS NULL
                """, evidence.decision().name(), impact == null ? null : impact.name(), evidence.reason(), evidence.source(),
                at(evidence.observedAt()), evidenceJson, target.batchId(), target.agentId(), target.generation());
    }

    void deferTarget(Target target, Instant now) {
        jdbc.update("""
                UPDATE cluster_rule_batch_target SET deferred_at=?
                WHERE batch_id=? AND agent_id=? AND decision IS NULL
                """, at(now), target.batchId(), target.agentId());
    }

    Batch applying(Batch lease) {
        var batch = fenced(lease);
        if (batch == null || batch.status() != BatchStatus.SYNCING || !jdbc.queryForList("""
                SELECT agent_id FROM cluster_rule_batch_target WHERE batch_id=? AND decision IS NULL LIMIT 1
                """, String.class, batch.id()).isEmpty()) return null;
        // Give the downstream transaction its own complete lease window after synchronizing hosts.
        jdbc.update("UPDATE cluster_rule_batch SET status='APPLYING',lease_until=? WHERE id=?",
                at(now().plus(APPLY_LEASE)), batch.id());
        return rules.findBatch(batch.clusterId(), batch.id());
    }

    private static boolean matches(Current current, Batch batch) {
        return current != null && batch != null && current.status() == RuleStatus.ENABLED
                && current.ruleVersion() == batch.ruleVersion() && current.pauseEpoch() == batch.pauseEpoch()
                && current.executorId() == batch.executorId();
    }

    private static boolean open(BatchStatus state) {
        return state == BatchStatus.QUEUED || state == BatchStatus.SYNCING || state == BatchStatus.APPLYING;
    }

    private static Duration leaseFor(BatchStatus phase) {
        return phase == BatchStatus.APPLYING ? APPLY_LEASE : LEASE;
    }

    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static Timestamp at(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Target readTarget(ResultSet rs, int row) throws SQLException {
        return new Target(rs.getLong("batch_id"), rs.getString("agent_id"), rs.getLong("generation"),
                rs.getString("hostname"), rs.getObject("run_id", Long.class), rs.getBoolean("member_before"),
                rs.getBoolean("pinned"), null, null, rs.getString("reason"), rs.getString("source"),
                null, rs.getString("evidence_json"));
    }

    record BatchKey(long clusterId, long id) {}

    record BoundTarget(String agentId, long generation, long runId) {}
}
