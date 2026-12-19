package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.Predicate;
import com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.Sample;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Binding;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.unavailable;

@Service
@RequiredArgsConstructor
public class AiOpsRepairLibrary {
    public enum ScopeKind { HOST, CLUSTER, GENERAL }

    public record Experience(long id, ScopeKind scope, String title, String summary, String cause, String conditions,
                             String hostId, Long clusterId, List<String> verifiedHostIds,
                             @JsonInclude(JsonInclude.Include.NON_NULL) Long incidentId,
                             Long scriptId, Long scriptVersion, LocalDateTime createdAt) {}

    public record Authorization(long id, String status, String hostId, Long scriptVersion) {}

    public record Verification(long attemptId, String status, String taskId, String jobId, String cause,
                               List<Predicate> prerequisites, List<Predicate> postconditions, List<Sample> before,
                               List<Sample> atSend, LocalDateTime receiptAt, List<Sample> after,
                               String releaseBasis) {}

    public record Version(long id, Long scriptId, Integer libraryVersion, String interpreter,
                          String scriptPreview, List<String> parameterNames) {}

    public record Detail(List<Authorization> authorizations, String approvalStatus, Long scriptVersion,
                         Verification verification) {}

    // Tool responses enter shared chat. Only the owner API may add grants and the release basis.
    public record References(List<Experience> experiences) {}
    public record ToolStatus(Long scriptVersion, ToolVerification verification) {}
    public record ToolVerification(long attemptId, String status, String taskId, String jobId, String cause,
                                   List<Predicate> prerequisites, List<Predicate> postconditions, List<Sample> before,
                                   List<Sample> atSend, LocalDateTime receiptAt, List<Sample> after) {
        boolean inFlight() {
            return "DISPATCHED".equals(status) || "VERIFYING".equals(status);
        }

        Verification forOwner(String releaseBasis) {
            return new Verification(attemptId, status, taskId, jobId, cause, prerequisites, postconditions,
                    before, atSend, receiptAt, after, releaseBasis);
        }
    }

    private final AiOpsRepairStore store;
    private final AiOpsRepairService repairs;
    private final LiteUserAccess users;
    private final SensitiveDataFilter filter;
    private final AuditLogService audit;
    private final HostAclService hosts;

    private static final String EXPERIENCES = """
            SELECT e.*,i.id AS incident_id,a.actor_id,a.agent_id,a.intent_json,v.id AS asset_id,s.id AS script_id
            """ + AiOpsRepairStore.VERIFIED_EXPERIENCES + """
              LEFT JOIN ai_ops_incident i ON i.id=a.incident_id AND i.actor_id=a.actor_id
                AND i.plan_id=a.plan_id AND i.session_id=a.session_id
            """;

    @Transactional(readOnly = true)
    public List<Experience> list(long actor) {
        users.requireActive(actor);
        return store.jdbc.query(EXPERIENCES + " ORDER BY e.id DESC LIMIT 100", experience(actor));
    }

    @Transactional(readOnly = true)
    public Version version(long actor, long id) {
        users.requireActive(actor);
        var asset = store.experienceAsset(id).orElseThrow(() -> new BusinessException(404, "Repair version not found"));
        return new Version(asset.id(), asset.scriptId(), asset.libraryVersion(), "/bin/sh",
                filter.filter(asset.execution().script()), List.copyOf(asset.execution().parameters().keySet()));
    }

    @Transactional(readOnly = true)
    public References references(AiToolContext context, Binding binding) {
        var scope = repairs.requireToolScope(context, binding, false);
        var mapper = experience(binding.actorId());
        // A successful reuse is also published. Keep original proposals ahead of derived runs.
        var matches = new ArrayList<>(store.jdbc.query(EXPERIENCES + """
                WHERE e.scope_kind='HOST' AND a.agent_id=? AND a.generation=?
                ORDER BY CASE WHEN a.pending_task_id IS NULL THEN 1 ELSE 0 END, e.id DESC LIMIT 20
                """, mapper, binding.agentId(), binding.generation()));
        if (!scope.clusterIds().isEmpty()) {
            var ids = scope.clusterIds().stream().sorted().toList();
            String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
            matches.addAll(store.jdbc.query(EXPERIENCES + " WHERE e.scope_kind='CLUSTER' AND e.cluster_id IN ("
                    + placeholders + ") ORDER BY e.id DESC LIMIT 20", mapper, ids.toArray()));
        }
        matches.addAll(store.jdbc.query(EXPERIENCES + " WHERE e.scope_kind='GENERAL' ORDER BY e.id DESC LIMIT 20", mapper));
        return new References(List.copyOf(matches));
    }

    @Transactional(readOnly = true)
    public boolean awaitingVerification(Binding binding, long attemptId) {
        return Boolean.TRUE.equals(store.jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ai_ops_repair_attempt
                    WHERE id=? AND actor_id=? AND session_id=? AND incident_id=? AND plan_id=?
                      AND agent_id=? AND generation=? AND state IN ('DISPATCHED','VERIFYING'))
                """, Boolean.class, attemptId, binding.actorId(), binding.sessionId(), binding.incidentId(),
                binding.planId(), binding.agentId(), binding.generation()));
    }

    @Transactional(readOnly = true)
    public ToolStatus toolStatus(AiToolContext context, Binding binding) {
        repairs.requireToolScope(context, binding, false);
        users.requireActive(binding.actorId());
        return store.latestForOwner(binding.actorId(), binding.incidentId())
                .map(attempt -> new ToolStatus(store.experienceVersion(attempt.assetId()), verification(attempt)))
                .orElseGet(() -> new ToolStatus(null, null));
    }

    @Transactional
    public long share(AiToolContext context, Binding binding, long sourceId, ScopeKind scope, Long clusterId,
                      String title, String summary) {
        var allowed = repairs.requireToolScope(context, binding, false);
        if (scope == null || scope == ScopeKind.HOST
                || (scope == ScopeKind.CLUSTER && (clusterId == null || !allowed.clusterIds().contains(clusterId)))
                || (scope == ScopeKind.GENERAL && clusterId != null)) throw unavailable("Invalid experience scope");
        long origin = store.one("""
                SELECT e.origin_attempt_id FROM ai_ops_repair_experience e
                  JOIN ai_ops_repair_attempt a ON a.id=e.origin_attempt_id
                 WHERE e.id=? AND e.scope_kind='HOST' AND a.state='VERIFIED' AND a.agent_id=? AND a.generation=?
                """, (rs, n) -> rs.getLong(1), sourceId, binding.agentId(), binding.generation())
                .orElseThrow(() -> unavailable("Local verified experience required"));
        return store.insert("""
                INSERT INTO ai_ops_repair_experience(origin_attempt_id,scope_kind,cluster_id,title,summary)
                VALUES (?,?,?,?,?)
                """, origin, scope.name(), clusterId, filter.filter(AiOpsRepairService.text(title, 128, "Experience title")),
                filter.filter(AiOpsRepairService.text(summary, 1024, "Experience summary")));
    }

    @Transactional(readOnly = true)
    public Detail details(long actor, long incidentId) {
        users.requireActive(actor);
        var current = store.latestForOwner(actor, incidentId).orElse(null);
        if (current == null) return new Detail(List.of(), null, null, null);
        var grant = current.authorizationId() == null ? null :
                store.authorization(current.authorizationId(), false)
                        .filter(g -> g.actorId() == actor && g.agentId().equals(current.binding().agentId())
                                && g.generation() == current.binding().generation()).orElse(null);
        var approval = AiOpsRepairApproval.read(store, current, grant);
        var verification = verification(current);
        var authorization = grant == null ? null : authorization(grant);
        Long version = grant != null && Objects.equals(grant.assetId(), current.assetId())
                ? authorization.scriptVersion() : store.experienceVersion(current.assetId());
        return new Detail(authorization == null ? List.of() : List.of(authorization), approval.status(), version,
                verification == null ? null : verification.forOwner(approval.releaseBasis()));
    }

    private ToolVerification verification(AiOpsRepairStore.Attempt current) {
        return store.one("""
                SELECT before_json,send_before_json,after_json FROM ai_ops_repair_attempt WHERE id=? AND actor_id=?
                """, (rs, n) -> new ToolVerification(current.id(), current.state(), current.dispatchedTask(), current.jobId(),
                filter.filter(current.intent().cause()),
                current.intent().evidence().before(), current.intent().evidence().after(),
                samples(rs.getString(1)), samples(rs.getString(2)), current.receiptAt(), samples(rs.getString(3))),
                current.id(), current.binding().actorId()).orElse(null);
    }

    // Decode storage-local timestamps so the HTTP time codec can project every sample like receiptAt.
    private List<Sample> samples(String evidence) {
        Sample[] values = store.read(evidence, Sample[].class);
        return values == null ? null : List.of(values);
    }

    @Transactional
    public void revoke(long actor, long id) {
        var user = users.requireActive(actor);
        var grant = store.authorization(id, true).orElseThrow(() -> new BusinessException(404, "Repair authorization not found"));
        if (grant.actorId() != actor) throw new BusinessException(403, "Personal authorization required");
        if ("REVOKED".equals(grant.state())) return;
        store.jdbc.update("""
                UPDATE ai_ops_repair_authorization SET state='REVOKED',revoked_by=?,revoked_at=CURRENT_TIMESTAMP(6)
                 WHERE id=?
                """, actor, id);
        audit.logSync(actor, user.getUsername(), "AI_OPS_REPAIR_REVOKE", "ai_ops_authorization",
                String.valueOf(id), "origin_attempt=" + grant.originId(), null, "success");
    }

    private RowMapper<Experience> experience(long viewer) {
        return (rs, n) -> {
            var intent = store.read(rs.getString("intent_json"), AiOpsRepairStore.Intent.class);
            String host = rs.getString("agent_id");
            var scope = ScopeKind.valueOf(rs.getString("scope_kind"));
            Long origin = rs.getLong("actor_id") == viewer ? rs.getObject("incident_id", Long.class) : null;
            return new Experience(rs.getLong("id"), scope, filter.filter(rs.getString("title")), filter.filter(rs.getString("summary")),
                    filter.filter(intent.cause()), store.json(intent.evidence().before()), scope == ScopeKind.HOST ? host : null,
                    rs.getObject("cluster_id", Long.class), List.of(host), origin,
                    rs.getObject("script_id", Long.class), rs.getObject("asset_id", Long.class),
                    rs.getObject("created_at", LocalDateTime.class));
        };
    }

    private Authorization authorization(AiOpsRepairStore.Authorization grant) {
        String status = grant.state();
        if (!grant.currentConsent() && ("ACTIVE".equals(status) || "PENDING".equals(status))) status = "INACTIVE";
        if ("ACTIVE".equals(status) && (!hosts.isActiveGeneration(grant.actorId(), grant.agentId(), grant.generation())
                || grant.assetId() == null || store.asset(grant.assetId())
                .filter(asset -> repairs.assetCurrent(grant.actorId(), asset)).isEmpty())) status = "STALE";
        return new Authorization(grant.id(), status, grant.agentId(), store.experienceVersion(grant.assetId()));
    }
}
