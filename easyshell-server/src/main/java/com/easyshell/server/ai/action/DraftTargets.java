package com.easyshell.server.ai.action;

import com.easyshell.server.ai.action.BusinessDraft.DraftFields;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.HostPermissionQueryService;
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
    private enum Check { READ, EDIT, CONFIRM }
    private final JdbcTemplate jdbc;
    private final ResourceAgentService resources;
    private final HostPermissionQueryService permissions;

    record Snapshot(Map<String, Long> generations, Map<String, Long> revisions) {
        static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of());
    }

    Snapshot initial(AiToolContext context, String hint) {
        if (ResourceScopes.isBound(context.scope())) {
            for (var parent : ResourceScopes.parentProofs(context.scope())) {
                if (!parent.equals(resources.requireExactReadScopeInCurrentTransaction(parent))) throw conflict();
            }
            var captured = new TreeMap<String, Long>();
            for (var host : ResourceScopes.selectedHosts(context.scope())) {
                if (captured.put(host.hostId(), host.generation()) != null) throw conflict();
            }
            if (captured.size() > LIMIT) return Snapshot.EMPTY;
            var selected = new Snapshot(captured, Map.of());
            if (!selected.equals(resolve(context.userId(), "agent", List.copyOf(captured.keySet()), Check.READ))) {
                throw conflict();
            }
            return selected;
        }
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
        return suggested != null && match.equals(suggested.generations()) ? suggested : Snapshot.EMPTY;
    }

    Snapshot review(long actor, DraftFields fields, boolean lock) {
        return fields.hasHosts() ? resolve(actor, fields.targetType(), fields.targetIds(), lock ? Check.CONFIRM : Check.READ)
                : Snapshot.EMPTY;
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
        boolean lock = check == Check.CONFIRM;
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
        var generations = new TreeMap<String, Long>();
        for (var host : allowed) {
            if (!host.execute() || host.generation() <= 0
                    || generations.put(host.agentId(), host.generation()) != null) return null;
        }
        if (clusters.isEmpty() && !generations.keySet().equals(Set.copyOf(ids))) return null;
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
                ORDER BY i.agent_id
                """ + suffix, params, rs -> {
            if (rs.getString(1).equals(rs.getString(3))) current.put(rs.getString(1), rs.getLong(2));
        });
        return current.equals(generations) ? new Snapshot(current, revisions) : null;
    }
}
