package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.ops.repair.AiOpsRepairScope.Binding;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.fasterxml.jackson.databind.JsonNode;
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
                             String hostId, Long clusterId, List<String> verifiedHostIds, long incidentId,
                             Long scriptId, Long scriptVersion, LocalDateTime createdAt) {}

    public record Authorization(long id, String status, String hostId, Long scriptVersion) {}

    public record Verification(long attemptId, String status, String taskId, String jobId, String cause,
                               JsonNode prerequisites, JsonNode postconditions, JsonNode before,
                               JsonNode atSend, LocalDateTime receiptAt, JsonNode after,
                               String releaseBasis) {}

    public record Version(long id, Long scriptId, Integer libraryVersion, String interpreter,
                          String scriptPreview, List<String> parameterNames) {}

    public record Detail(List<Authorization> authorizations, String approvalStatus, Long scriptVersion,
                         Verification verification) {}

    public record References(List<Experience> experiences, List<Authorization> authorizations) {}

    private final AiOpsRepairStore store;
    private final AiOpsRepairService repairs;
    private final LiteUserAccess users;
    private final SensitiveDataFilter filter;
    private final AuditLogService audit;
    private final HostAclService hosts;

    private static final String EXPERIENCES = """
            SELECT e.*, a.incident_id,a.agent_id,a.intent_json,v.id AS asset_id,v.script_id
              FROM ai_ops_repair_experience e
              JOIN ai_ops_repair_attempt a ON a.id=e.origin_attempt_id
              JOIN ai_ops_repair_asset v ON v.id=a.asset_id
            """;

    @Transactional(readOnly = true)
    public List<Experience> list(long actor) {
        users.requireActive(actor);
        return store.jdbc.query(EXPERIENCES + " ORDER BY e.id DESC LIMIT 100", experience());
    }

    @Transactional(readOnly = true)
    public Version version(long actor, long id) {
        users.requireActive(actor);
        var asset = store.asset(id).orElseThrow(() -> new BusinessException(404, "Repair version not found"));
        return new Version(asset.id(), asset.scriptId(), asset.libraryVersion(), "/bin/sh",
                filter.filter(asset.execution().script()), List.copyOf(asset.execution().parameters().keySet()));
    }

    @Transactional(readOnly = true)
    public References references(Binding binding) {
        var scope = repairs.requireScope(binding, false);
        var matches = new ArrayList<>(store.jdbc.query(EXPERIENCES + """
                WHERE e.scope_kind='HOST' AND a.agent_id=? AND a.generation=?
                ORDER BY e.id DESC LIMIT 20
                """, experience(), binding.agentId(), binding.generation()));
        if (!scope.clusterIds().isEmpty()) {
            var ids = scope.clusterIds().stream().sorted().toList();
            String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
            matches.addAll(store.jdbc.query(EXPERIENCES + " WHERE e.scope_kind='CLUSTER' AND e.cluster_id IN ("
                    + placeholders + ") ORDER BY e.id DESC LIMIT 20", experience(), ids.toArray()));
        }
        matches.addAll(store.jdbc.query(EXPERIENCES + " WHERE e.scope_kind='GENERAL' ORDER BY e.id DESC LIMIT 20", experience()));
        var authorizations = store.jdbc.query("""
                SELECT id FROM ai_ops_repair_authorization
                WHERE actor_id=? AND agent_id=? AND generation=? AND state='ACTIVE'
                ORDER BY id DESC LIMIT 20
                """, (rs, n) -> rs.getLong("id"), binding.actorId(), binding.agentId(), binding.generation());
        var active = authorizations.stream().map(id -> store.authorization(id, false).map(this::authorization).orElse(null))
                .filter(Objects::nonNull).filter(grant -> "ACTIVE".equals(grant.status())).toList();
        return new References(List.copyOf(matches), active);
    }

    @Transactional
    public long share(Binding binding, long sourceId, ScopeKind scope, Long clusterId, String title, String summary) {
        var allowed = repairs.requireScope(binding, false);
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
        var current = store.byIncident(incidentId).stream().findFirst().orElse(null);
        if (current == null) return new Detail(List.of(), null, null, null);
        var grant = current.authorizationId() == null ? null :
                store.authorization(current.authorizationId(), false).map(this::authorization).orElse(null);
        String approvalStatus = current.pendingTask() == null ? null : store.one("""
                SELECT status FROM dispatch_confirmation WHERE pending_task_id=?
                """, (rs, n) -> rs.getString("status"), current.pendingTask()).orElse(null);
        var verification = store.one("""
                SELECT before_json,send_before_json,after_json FROM ai_ops_repair_attempt WHERE id=?
                """, (rs, n) -> new Verification(current.id(), current.state(), current.dispatchedTask(), current.jobId(),
                filter.filter(current.intent().cause()),
                store.read(store.json(current.intent().evidence().before()), JsonNode.class),
                store.read(store.json(current.intent().evidence().after()), JsonNode.class),
                store.read(rs.getString(1), JsonNode.class),
                store.read(rs.getString(2), JsonNode.class), current.receiptAt(), store.read(rs.getString(3), JsonNode.class),
                current.dispatchedTask() == null ? null
                        : current.pendingTask() == null ? "REUSE_AUTHORIZATION" : "PERSONAL_CONFIRMATION"), current.id()).orElse(null);
        return new Detail(grant == null ? List.of() : List.of(grant), approvalStatus, current.assetId(), verification);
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

    private RowMapper<Experience> experience() {
        return (rs, n) -> {
            var intent = store.read(rs.getString("intent_json"), AiOpsRepairStore.Intent.class);
            String host = rs.getString("agent_id");
            var scope = ScopeKind.valueOf(rs.getString("scope_kind"));
            return new Experience(rs.getLong("id"), scope, filter.filter(rs.getString("title")), filter.filter(rs.getString("summary")),
                    filter.filter(intent.cause()), store.json(intent.evidence().before()), scope == ScopeKind.HOST ? host : null,
                    rs.getObject("cluster_id", Long.class), List.of(host), rs.getLong("incident_id"),
                    rs.getObject("script_id", Long.class), rs.getObject("asset_id", Long.class),
                    rs.getObject("created_at", LocalDateTime.class));
        };
    }

    private Authorization authorization(AiOpsRepairStore.Authorization grant) {
        String status = grant.state();
        if ("ACTIVE".equals(status) && (!hosts.isActiveGeneration(grant.actorId(), grant.agentId(), grant.generation())
                || grant.assetId() == null || store.asset(grant.assetId())
                .filter(asset -> repairs.assetCurrent(grant.actorId(), asset)).isEmpty())) status = "STALE";
        return new Authorization(grant.id(), status, grant.agentId(), grant.assetId());
    }
}
