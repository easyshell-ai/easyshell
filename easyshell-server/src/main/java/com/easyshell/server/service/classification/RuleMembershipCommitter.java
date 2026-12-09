package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostTagMemberships;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsView;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

import static com.easyshell.server.service.classification.RuleModels.*;
import static com.easyshell.server.service.classification.RuleRepository.timestamp;

/** Serializes actual rule membership, exceptions and receipts under the cluster parent. */
@Service
public class RuleMembershipCommitter implements RuleMembership {
    private static final Set<String> SYNC_UNAVAILABLE_REASONS = Set.of(
            "AGENT_NOT_CONNECTED", "NOT_SENT", "DEADLINE_EXPIRED", "OUTCOME_UNKNOWN", "PROBE_EXECUTION_FAILED",
            "INVALID_PROBE_OUTPUT", "INVALID_RECEIPT_TIME", "INVALID_BINDING", "ACTOR_UNAVAILABLE");

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ClusterMembershipService memberships;
    private final ClusterCustomFieldService fields;
    private final HostTagMemberships tags;
    private final RuleRepository rules;
    private final HostFactsService facts;
    private final RuleShellService shell;

    public RuleMembershipCommitter(JdbcTemplate jdbc, ClusterMembershipService memberships,
                                   ClusterCustomFieldService fields, HostTagMemberships tags,
                                   RuleRepository rules, HostFactsService facts, RuleShellService shell) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.memberships = memberships;
        this.fields = fields;
        this.tags = tags;
        this.rules = rules;
        this.facts = facts;
        this.shell = shell;
    }

    /** Called after the queue commits its APPLYING claim and target bindings. */
    @Transactional(isolation = Isolation.READ_COMMITTED, propagation = Propagation.REQUIRES_NEW)
    public boolean apply(long clusterId, long batchId, String leaseToken) {
        var revision = memberships.lockRevision(clusterId);
        if (revision.isEmpty()) return false;
        Batch batch = rules.findBatch(clusterId, batchId);
        if (batch != null && batch.status() == BatchStatus.APPLIED) return true;
        Current rule = rules.findCurrent(clusterId);
        if (!eligible(rule, batch, leaseToken)) return false;

        Version version = rules.findVersion(clusterId, batch.ruleVersion());
        if (version == null || batch.deadlineAt() == null) throw new IllegalStateException("Incomplete rule batch");
        List<BoundTarget> targets = jdbc.query("""
                SELECT agent_id,generation,run_id,decision,reason
                FROM cluster_rule_batch_target WHERE batch_id=?
                """, (rs, row) -> new BoundTarget(rs.getString(1), rs.getLong(2), rs.getObject(3, Long.class),
                        rs.getString(4), rs.getString(5)), batchId).stream()
                .sorted(Comparator.comparing(BoundTarget::agentId)).toList();
        Instant graceEndsAt = batch.deadlineAt().plus(HostFactsService.BATCH_COLLECTION_GRACE);
        var sameGeneration = new ArrayList<String>();
        var hostStates = new HashMap<String, HostState>();
        for (BoundTarget target : targets) {
            String hostId = target.agentId();
            Long generation = lockApplyTarget(() -> lockGeneration(hostId, true), graceEndsAt, null);
            if (generation == null) {
                hostStates.put(hostId, HostState.DEADLINE_EXPIRED);
            } else if (generation == target.generation()) {
                sameGeneration.add(hostId);
            }
        }
        if (!lockActiveActor(batch.executorId())) return needsAttention(rule, batch, "RULE_EXECUTOR_UNAVAILABLE");

        // Managed uninstall writes the agent row under the provision owner and its
        // actor lock, independently of the host ledger. Read/lock it only after our actor.
        for (String hostId : sameGeneration) {
            hostStates.put(hostId, lockApplyTarget(() -> lockHostState(hostId, true), graceEndsAt, HostState.DEADLINE_EXPIRED));
        }
        Set<Long> ruleTags = RuleEvaluator.tagIds(version.rule());
        if (!tags.lockTags(ruleTags).keySet().equals(ruleTags)) return needsAttention(rule, batch, "RULE_TAG_MISSING");

        Map<Long, Object> normalized;
        try {
            // Field definitions and default values change only through rule version publication.
            normalized = fields.validateValues(clusterId, version.autoAddFieldValues());
        } catch (BusinessException invalid) {
            if (invalid.getCode() != 400) throw invalid;
            return needsAttention(rule, batch, "RULE_FIELDS_INVALID");
        }

        Set<String> members = new HashSet<>(jdbc.queryForList(
                "SELECT agent_id FROM cluster_agent WHERE cluster_id=?", String.class, clusterId));
        Set<String> pinned = new HashSet<>(jdbc.queryForList(
                "SELECT agent_id FROM cluster_rule_pin WHERE cluster_id=?", String.class, clusterId));
        Map<String, Set<Long>> tagged = readBatchTags(batchId, ruleTags);
        var tagNames = RuleEvaluator.readsTagNames(version.rule())
                ? RuleTagNames.byHost(RuleTagNames.read(named, Set.copyOf(sameGeneration), true))
                : Map.<String, Map<Long, String>>of();
        Map<String, HostFactsView> storedFacts = Map.of();
        if (version.storedFactsOnly() && !RuleEvaluator.requiredSections(version.rule()).isEmpty()) {
            var live = new HashMap<String, Long>();
            for (BoundTarget target : targets) {
                if (hostStates.get(target.agentId()) == HostState.ACTIVE) live.put(target.agentId(), target.generation());
            }
            storedFacts = facts.readMany(live);
        }
        var additions = new ArrayList<String>();
        var removals = new ArrayList<String>();
        var counts = new EnumMap<Impact, Integer>(Impact.class);
        Instant evaluatedAt = Instant.now();
        boolean usesShell = !version.storedFactsOnly() && !RuleEvaluator.shellChecks(version.rule()).isEmpty();
        for (BoundTarget target : targets) {
            boolean member = members.contains(target.agentId());
            boolean fixed = pinned.contains(target.agentId());
            HostState hostState = hostStates.getOrDefault(target.agentId(), HostState.MISSING);
            boolean current = hostState == HostState.ACTIVE;
            Set<Long> presentTags = current ? tagged.getOrDefault(target.agentId(), Set.of()) : Set.of();
            var presentNames = current ? tagNames.getOrDefault(target.agentId(), Map.of()) : Map.<Long, String>of();
            HostFactsView evidenceView = storedFacts.get(target.agentId());
            if (!version.storedFactsOnly() && current && target.runId() != null) {
                evidenceView = facts.readExactBatchEvidence(target.agentId(), target.generation(), target.runId(),
                        batch.queuedAt(), batch.deadlineAt());
            }
            var shellRuns = current && usesShell ? shell.batchRuns(batch, target.agentId(), target.generation())
                    : Map.<String, RuleShellService.Run>of();
            Evidence evidence = current
                    ? RuleEvaluator.evaluate(version.rule(), target.agentId(), target.generation(), evidenceView,
                              presentTags, presentNames.values(), evaluatedAt,
                              check -> RuleShellService.evidence(check, shellRuns, evaluatedAt))
                    : new Evidence(Decision.UNKNOWN, hostState.unavailableReason, null, null);
            if (current && evidence.decision() == Decision.UNKNOWN
                    && ("EVIDENCE_UNAVAILABLE".equals(evidence.reason()) || "SHELL_NO_RESULT".equals(evidence.reason()))
                    && Decision.UNKNOWN.name().equals(target.syncDecision())
                    && target.syncReason() != null && SYNC_UNAVAILABLE_REASONS.contains(target.syncReason())) {
                evidence = new Evidence(Decision.UNKNOWN, target.syncReason(), null, null);
            }
            Impact impact = impact(evidence.decision(), member, fixed);
            if (impact != null) counts.merge(impact, 1, Integer::sum);
            if (impact == Impact.ADD) additions.add(target.agentId());
            if (impact == Impact.REMOVE) removals.add(target.agentId());

            Set<Long> observedTags = new TreeSet<>(presentTags);
            observedTags.addAll(presentNames.keySet());
            int updated = jdbc.update("""
                    UPDATE cluster_rule_batch_target
                    SET member_before=?,pinned=?,decision=?,impact=?,reason=?,source=?,observed_at=?,evidence_json=?
                    WHERE batch_id=? AND agent_id=?
                    """, member, fixed, evidence.decision().name(), impact == null ? null : impact.name(),
                    evidence.reason(), evidence.source(), timestamp(evidence.observedAt()),
                      rules.encode(evidenceReferences(evidence, target.runId(), evidenceView, observedTags,
                             shellRuns.values().stream().map(RuleShellService.Run::id).sorted().toList())),
                     batchId, target.agentId());
            if (updated != 1) throw new IllegalStateException("Missing bound rule batch target");
        }
        for (String id : removals) fields.deleteMember(clusterId, id);
        long appliedRevision = memberships.applyRuleChanges(clusterId, revision.get(), additions, removals);
        fields.saveValues(clusterId, additions, normalized);
        finish(batch, BatchStatus.APPLIED, null, appliedRevision, counts);
        return true;
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void pin(long clusterId, long actorId, String agentId, long expectedGeneration, Map<String, Object> fieldValues) {
        long revision = memberships.requireParent(clusterId);
        requirePinAuthority(clusterId, actorId, agentId, expectedGeneration);
        if (lockHostState(agentId, false) != HostState.ACTIVE) {
            throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Host is unavailable for pinning");
        }
        boolean member = !jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=? AND agent_id=?",
                String.class, clusterId, agentId).isEmpty();
        Map<Long, Object> normalized;
        try {
            normalized = member ? fields.validateUpdateValues(clusterId, fieldValues) : fields.validateValues(clusterId, fieldValues);
        } catch (BusinessException invalid) {
            if (invalid.getCode() != 400) throw invalid;
            throw new BusinessException(400, "RULE_FIELDS_INVALID", invalid.getMessage());
        }
        if (!member) memberships.applyRuleChanges(clusterId, revision, List.of(agentId), List.of());
        jdbc.update("""
                INSERT INTO cluster_rule_pin(cluster_id,agent_id,pinned_by,pinned_at) VALUES(?,?,?,CURRENT_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE pinned_by=pinned_by
                """, clusterId, agentId, actorId);
        fields.saveValues(clusterId, List.of(agentId), normalized);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void unpin(long clusterId, long actorId, String agentId, long expectedGeneration) {
        memberships.requireParent(clusterId);
        requirePinAuthority(clusterId, actorId, agentId, expectedGeneration);
        if (lockHostState(agentId, false) == HostState.MISSING) {
            throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Host no longer exists");
        }
        jdbc.update("DELETE FROM cluster_rule_pin WHERE cluster_id=? AND agent_id=?", clusterId, agentId);
    }

    private void requirePinAuthority(long clusterId, long actorId, String agentId, long generation) {
        if (rules.findCurrent(clusterId) == null) throw new BusinessException(404, "Cluster rule not found");
        if (generation <= 0 || lockGeneration(agentId, false) != generation) {
            throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Host identity changed while updating its pin");
        }
        if (!lockActiveActor(actorId)) throw new BusinessException(403, "Active user required");
    }

    private long lockGeneration(String agentId, boolean nowait) {
        var generations = jdbc.query("SELECT generation,active FROM host_identity WHERE agent_id=? FOR UPDATE"
                        + (nowait ? " NOWAIT" : ""),
                (rs, row) -> rs.getBoolean(2) ? rs.getLong(1) : 0L, agentId);
        return generations.isEmpty() ? 0 : generations.get(0);
    }

    private HostState lockHostState(String agentId, boolean nowait) {
        var states = jdbc.query("SELECT lifecycle_state FROM agent WHERE id=? FOR UPDATE" + (nowait ? " NOWAIT" : ""),
                (rs, row) -> "DELETING".equals(rs.getString(1)) ? HostState.DELETING : HostState.ACTIVE, agentId);
        return states.isEmpty() ? HostState.MISSING : states.get(0);
    }

    private boolean lockActiveActor(long actor) {
        try {
            return jdbc.queryForList("SELECT status FROM sys_user WHERE id=? FOR UPDATE NOWAIT",
                    Integer.class, actor).equals(List.of(1));
        } catch (DataAccessException failure) {
            if (statementNowait(failure)) {
                throw new BusinessException(409, "RULE_BUSY", "Rule actor is busy; try again");
            }
            throw failure;
        }
    }

    private static <T> T lockApplyTarget(Supplier<T> read, Instant graceEndsAt, T expired) {
        try {
            return read.get();
        } catch (DataAccessException failure) {
            if (!statementNowait(failure)) throw failure;
            if (Instant.now().isBefore(graceEndsAt)) throw RuleService.busy();
            return expired;
        }
    }

    private static boolean statementNowait(DataAccessException failure) {
        // Only these NOWAIT failures abort the statement without rolling back the transaction.
        return failure.getCause() instanceof SQLException sql
                && (sql.getErrorCode() == 3572 || sql.getErrorCode() == 50200);
    }

    private static boolean eligible(Current rule, Batch batch, String leaseToken) {
        return rule != null && batch != null && rule.status() == RuleStatus.ENABLED
                && rule.ruleVersion() == batch.ruleVersion() && rule.pauseEpoch() == batch.pauseEpoch()
                && rule.executorId() == batch.executorId() && batch.status() == BatchStatus.APPLYING
                && leaseToken != null && leaseToken.equals(batch.leaseToken())
                && batch.leaseUntil() != null && Instant.now().isBefore(batch.leaseUntil());
    }

    private void finish(Batch batch, BatchStatus status, String reason, Long revision, Map<Impact, Integer> counts) {
        Instant now = Instant.now();
        int updated = jdbc.update("""
                UPDATE cluster_rule_batch SET status=?,reason=?,finished_at=?,lease_token=NULL,lease_until=NULL,
                    membership_revision=?,count_add=?,count_remove=?,count_retain=?,count_unknown=?
                WHERE cluster_id=? AND id=? AND status='APPLYING' AND rule_version=? AND pause_epoch=?
                    AND executor_id=? AND lease_token=? AND lease_until>?
                """, status.name(), reason, timestamp(now), revision,
                count(counts, Impact.ADD), count(counts, Impact.REMOVE), count(counts, Impact.RETAIN),
                count(counts, Impact.UNKNOWN), batch.clusterId(), batch.id(), batch.ruleVersion(), batch.pauseEpoch(),
                batch.executorId(), batch.leaseToken(), timestamp(now));
        if (updated != 1) throw new BusinessException(409, "RULE_BUSY", "Rule batch lease expired during commit");
    }

    private static Integer count(Map<Impact, Integer> counts, Impact impact) {
        return counts == null ? null : counts.getOrDefault(impact, 0);
    }

    private boolean needsAttention(Current rule, Batch batch, String reason) {
        finish(batch, BatchStatus.FAILED, reason, null, null);
        rules.updateCurrent(new Current(rule.clusterId(), rule.ruleVersion(), rule.executorId(),
                RuleStatus.NEEDS_ATTENTION, reason, Math.addExact(rule.pauseEpoch(), 1), null));
        return false;
    }

    private Map<String, Set<Long>> readBatchTags(long batchId, Set<Long> tagIds) {
        if (tagIds.isEmpty()) return Map.of();
        return named.query("""
                SELECT t.agent_id,a.tag_id FROM cluster_rule_batch_target t
                JOIN agent_tag a ON a.agent_id=t.agent_id
                WHERE t.batch_id=:batch AND a.tag_id IN (:tags)
                """, Map.of("batch", batchId, "tags", tagIds), rs -> {
            var result = new HashMap<String, Set<Long>>();
            while (rs.next()) result.computeIfAbsent(rs.getString(1), key -> new HashSet<>()).add(rs.getLong(2));
            return result;
        });
    }

    private static Impact impact(Decision decision, boolean member, boolean fixed) {
        return switch (decision) {
            case UNKNOWN -> Impact.UNKNOWN;
            case MATCH -> member ? Impact.RETAIN : Impact.ADD;
            case MISS -> member ? (fixed ? Impact.RETAIN : Impact.REMOVE) : null;
        };
    }

    private static EvidenceReferences evidenceReferences(Evidence evidence, Long runId, HostFactsView view,
                                                        Set<Long> tagIds, List<String> shellRunIds) {
        var sections = view == null ? List.<SectionReference>of() : view.sections().stream()
                .filter(section -> "COMPLETE".equals(section.state()))
                .map(section -> new SectionReference(section.code(), section.observedAt()))
                .toList();
        return new EvidenceReferences(evidence, runId, sections, tagIds, shellRunIds);
    }

    private record BoundTarget(String agentId, long generation, Long runId, String syncDecision, String syncReason) { }
    private enum HostState {
        ACTIVE(null), DELETING("HOST_DELETING"), MISSING("CLUSTER_CANDIDATE_CHANGED"), DEADLINE_EXPIRED("DEADLINE_EXPIRED");

        private final String unavailableReason;

        HostState(String unavailableReason) {
            this.unavailableReason = unavailableReason;
        }
    }
    private record SectionReference(String section, Instant observedAt) { }
    private record EvidenceReferences(Evidence result, Long boundRunId, List<SectionReference> sections,
                                      Set<Long> presentTagIds, List<String> shellRunIds) { }
}
