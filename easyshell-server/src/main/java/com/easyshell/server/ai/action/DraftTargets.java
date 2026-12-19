package com.easyshell.server.ai.action;

import com.easyshell.server.ai.action.BusinessDraft.TargetSource;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.HostPermissionQueryVO;
import com.easyshell.server.service.HostPermissionQueryService;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.easyshell.server.ai.action.BusinessDrafts.conflict;

/** Catalog generations are preconditions. Only a fresh server lookup supplies the stored proof. */
@Component
@RequiredArgsConstructor
class DraftTargets {
    private static final int LIMIT = 50;
    private enum Check { READ, EDIT, CONFIRM, CONFIRM_ONLINE }
    private final JdbcTemplate jdbc;
    private final ResourceAgentService resources;
    private final HostPermissionQueryService permissions;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Snapshot(Map<String, Long> generations, Map<String, Long> revisions, TargetSource targetSource) {
        static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of());

        Snapshot {
            if (generations == null || revisions == null || generations.size() > LIMIT) throw DraftInputs.invalid();
            if (targetSource != null && switch (targetSource) {
                case ONLINE_GLOBAL, ONLINE_SCOPED -> generations.isEmpty() || !revisions.isEmpty();
                case ONLINE_EMPTY, ONLINE_LIMIT -> !generations.isEmpty() || !revisions.isEmpty();
                case HINT -> generations.size() != 1 || !revisions.isEmpty();
                case SCOPED -> !revisions.isEmpty();
                case MANUAL -> false;
            }) throw DraftInputs.invalid();
        }

        Snapshot(Map<String, Long> generations, Map<String, Long> revisions) {
            this(generations, revisions, null);
        }

        Snapshot withSource(TargetSource source) {
            return new Snapshot(generations, revisions, source);
        }

        boolean matches(Snapshot other) {
            return other != null && generations.equals(other.generations) && revisions.equals(other.revisions);
        }

        boolean online() {
            return targetSource == TargetSource.ONLINE_GLOBAL || targetSource == TargetSource.ONLINE_SCOPED;
        }
    }

    Snapshot initial(AiToolContext context, String type, Map<String, String> hints) {
        boolean plan = BusinessDrafts.PLAN.equals(type);
        String selector = hints.get("targetSelector");
        // A host grant is never a network endpoint grant, even in a resource chat.
        if ("NETWORK".equals(selector)) return Snapshot.EMPTY;
        boolean online = "ONLINE".equals(selector);
        if (ResourceScopes.isBound(context.scope())) {
            var proofs = ResourceScopes.parentProofs(context.scope());
            if (!proofs.isEmpty() && !proofs.equals(resources.requireExactReadScopesInCurrentTransaction(proofs))) throw conflict();
            var captured = new TreeMap<String, Long>();
            for (var host : ResourceScopes.selectedHosts(context.scope())) {
                if (captured.put(host.hostId(), host.generation()) != null) throw conflict();
            }
            if (online) return online(context.userId(), captured);
            if (captured.size() > LIMIT) return Snapshot.EMPTY;
            var selected = new Snapshot(captured, Map.of());
            if (!selected.equals(resolve(context.userId(), "agent", List.copyOf(captured.keySet()), Check.READ))) {
                throw conflict();
            }
            return plan ? selected.withSource(TargetSource.SCOPED) : selected;
        }
        if (online) return online(context.userId(), null);
        var hint = hints.get("host");
        if (hint == null || hint.isBlank() || hint.length() > 128 || !hint.equals(hint.strip())) return Snapshot.EMPTY;
        // Index-friendly equality narrows the candidates; byte equality rejects collating aliases.
        var matches = jdbc.query("""
                SELECT a.id,i.generation FROM agent a JOIN host_identity i ON i.agent_id=a.id
                WHERE i.active=1 AND i.generation>0 AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                  AND (a.id=? OR a.hostname=? OR a.ip=?)
                  AND (CAST(a.id AS BINARY(512))=CAST(? AS BINARY(512))
                    OR CAST(a.hostname AS BINARY(512))=CAST(? AS BINARY(512))
                    OR CAST(a.ip AS BINARY(512))=CAST(? AS BINARY(512))) LIMIT 2
                """, (rs, n) -> Map.of(rs.getString(1), rs.getLong(2)), hint, hint, hint, hint, hint, hint);
        if (matches.size() != 1) return Snapshot.EMPTY;
        var match = matches.get(0);
        var suggested = resolve(context.userId(), "agent", List.copyOf(match.keySet()), Check.READ);
        if (suggested == null || !match.equals(suggested.generations())) return Snapshot.EMPTY;
        return plan ? suggested.withSource(TargetSource.HINT) : suggested;
    }

    /** A bound empty selection is never a request to search the global catalog. */
    private Snapshot online(long actor, Map<String, Long> scope) {
        if (scope != null && scope.isEmpty()) return Snapshot.EMPTY.withSource(TargetSource.ONLINE_EMPTY);
        var candidates = new TreeMap<String, Long>();
        new NamedParameterJdbcTemplate(jdbc).query("""
                SELECT i.agent_id,i.generation,a.id FROM host_identity i JOIN agent a ON a.id=i.agent_id
                WHERE i.active=1 AND i.generation>0 AND a.status=1
                  AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                  AND CAST(a.id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))
                  %s ORDER BY i.agent_id LIMIT :limit
                """.formatted(scope == null ? "" : "AND i.agent_id IN (:ids)"),
                scope == null ? Map.of("limit", LIMIT + 1) : Map.of("limit", LIMIT + 1, "ids", scope.keySet()), rs -> {
            String id = rs.getString(1);
            long generation = rs.getLong(2);
            if (!id.equals(rs.getString(3)) || scope != null && !Long.valueOf(generation).equals(scope.get(id))
                    || candidates.put(id, generation) != null) throw conflict();
        });
        if (!candidates.equals(executable(permissions.query(actor, List.copyOf(candidates.keySet()))))) throw conflict();
        if (candidates.isEmpty()) return Snapshot.EMPTY.withSource(TargetSource.ONLINE_EMPTY);
        if (candidates.size() > LIMIT) return Snapshot.EMPTY.withSource(TargetSource.ONLINE_LIMIT);
        return new Snapshot(candidates, Map.of(), scope == null ? TargetSource.ONLINE_GLOBAL : TargetSource.ONLINE_SCOPED);
    }

    boolean review(long actor, DraftPublication.Row row, boolean lock) {
        var fields = row.fields();
        var expected = row.targets();
        if (!fields.hasHosts()) return expected.matches(Snapshot.EMPTY);
        var check = !lock ? Check.READ : expected.online() ? Check.CONFIRM_ONLINE : Check.CONFIRM;
        return expected.matches(resolve(actor, fields.targetType(), fields.targetIds(), check));
    }

    private static Map<String, Long> executable(List<HostPermissionQueryVO> allowed) {
        var generations = new TreeMap<String, Long>();
        for (var host : allowed) {
            if (!host.execute() || host.generation() <= 0
                    || generations.put(host.agentId(), host.generation()) != null) return null;
        }
        return generations;
    }

    Snapshot selection(long actor, BusinessDraft.Edit edit, boolean changed) {
        var fields = edit.fields();
        var observed = edit.expectedGenerations();
        boolean direct = fields.hasHosts() && !"cluster".equals(fields.targetType());
        if (!direct && observed != null) throw DraftInputs.invalid();
        if (!fields.hasHosts()) return Snapshot.EMPTY;
        var selected = resolve(actor, fields.targetType(), fields.targetIds(), Check.EDIT);
        if (selected == null || direct && (changed || observed != null) && !selected.generations().equals(observed)) {
            throw new BusinessException(400, "CHAT_DRAFT_TARGETS_CHANGED");
        }
        return selected;
    }

    /** A missing or unauthorized member invalidates the reviewed set, never silently shrinks it. */
    private Snapshot resolve(long actor, String type, List<String> ids, Check check) {
        if (ids.isEmpty()) return Snapshot.EMPTY;
        boolean lock = check == Check.CONFIRM || check == Check.CONFIRM_ONLINE;
        var revisions = new TreeMap<String, Long>();
        List<Long> clusters = List.of();
        var named = new NamedParameterJdbcTemplate(jdbc);
        String suffix = lock ? " FOR UPDATE" : "";
        if ("cluster".equals(type)) {
            try {
                clusters = ids.stream().map(Long::valueOf).sorted().toList();
            } catch (NumberFormatException malformed) {
                return null;
            }
            named.query("SELECT id,membership_revision FROM cluster WHERE id IN (:ids) ORDER BY id" + suffix,
                    Map.of("ids", clusters), rs -> {
                        revisions.put(Long.toString(rs.getLong(1)), rs.getLong(2));
                    });
            if (!revisions.keySet().equals(Set.copyOf(ids))) return null;
        }
        var allowed = clusters.isEmpty() ? permissions.query(actor, ids)
                : permissions.queryClusters(actor, clusters, LIMIT + 1);
        if (allowed.size() > LIMIT && check == Check.EDIT) throw new BusinessException(400, "CHAT_DRAFT_TARGET_LIMIT");
        if (allowed.isEmpty() || allowed.size() > LIMIT) return null;
        var generations = executable(allowed);
        if (generations == null || clusters.isEmpty() && !generations.keySet().equals(Set.copyOf(ids))) return null;
        // Match scan admission's ledger-before-agent order regardless of the join plan.
        var params = Map.of("ids", generations.keySet());
        if (lock) {
            var locked = named.queryForList("""
                    SELECT agent_id FROM host_identity WHERE agent_id IN (:ids) ORDER BY agent_id FOR UPDATE
                    """, params, String.class);
            if (!generations.keySet().equals(Set.copyOf(locked))) return null;
        }
        // Verify both physical IDs on case-insensitive databases.
        var current = new TreeMap<String, Long>();
        named.query("""
                SELECT i.agent_id,i.generation,a.id FROM host_identity i JOIN agent a ON a.id=i.agent_id
                WHERE i.agent_id IN (:ids) AND i.active=1 AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                %s ORDER BY i.agent_id
                """.formatted(check == Check.CONFIRM_ONLINE ? "AND a.status=1" : "") + suffix, params, rs -> {
            if (rs.getString(1).equals(rs.getString(3))) current.put(rs.getString(1), rs.getLong(2));
        });
        return current.equals(generations) ? new Snapshot(current, revisions) : null;
    }
}
