package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/** Read-only projection of the facts persisted by AiChatRuns; never reconstructs execution.
 * User work lifecycle is deliberately absent: a completed turn does not close user work.
 */
@Service
@RequiredArgsConstructor
public class WorkspaceStatusService {
    private final LiteUserAccess users;
    private final AiChatSessionRepository sessions;
    private final JdbcTemplate jdbc;

    // Same active-before-latest policy as AiChatRuns.latest, without content/events decoding or N+1.
    static final String RUN_FACTS = """
            SELECT r.session_id, r.run_id, r.status, r.finished, r.latest_sequence, r.created_at
            FROM ai_chat_run_snapshot r
            WHERE r.run_order = (
              SELECT x.run_order
              FROM ai_chat_run_snapshot x WHERE x.session_id = r.session_id
              ORDER BY x.finished ASC, x.created_at DESC, x.run_order DESC LIMIT 1
            )
            """;

    // API finalized is the persisted finished column, not inferred from status or events_json.
    public record RunFact(String sessionId, String runId, String status, boolean finalized, long statusVersion,
                          java.time.LocalDateTime startedAt) {}
    public record SessionStatus(String sessionId, String parentSessionId, Long workspaceClusterId,
                                String runId, String runStatus, boolean finalized, long statusVersion,
                                boolean active, int activeDescendantCount, String aggregateRunStatus,
                                Long startedAtEpochMs) {}
    public record Snapshot(String serverTime, List<SessionStatus> sessions) {}

    public Snapshot snapshot(Authentication authentication) {
        users.requireActive(authentication); // Before either query; no owner/resource-generation filtering on reads.
        var catalog = sessions.findAll();
        var facts = jdbc.query(RUN_FACTS, RUN_MAPPER);
        Map<String, RunFact> bySession = new HashMap<>();
        facts.forEach(fact -> bySession.put(fact.sessionId(), fact));
        Map<String, List<String>> children = new HashMap<>();
        catalog.forEach(session -> {
            if (session.getParentSessionId() != null)
                children.computeIfAbsent(session.getParentSessionId(), ignored -> new ArrayList<>()).add(session.getId());
        });
        var result = catalog.stream().map(session -> {
            RunFact own = bySession.get(session.getId());
            Set<String> descendants = new HashSet<>();
            collect(session.getId(), children, descendants);
            descendants.remove(session.getId());
            int activeDescendants = (int) descendants.stream().map(bySession::get).filter(Objects::nonNull)
                    .filter(fact -> !fact.finalized()).count();
            String aggregate = own != null && !own.finalized() ? own.status() : null;
            for (String id : descendants) {
                RunFact child = bySession.get(id);
                if (child != null && !child.finalized() && (aggregate == null || priority(child.status()) > priority(aggregate)))
                    aggregate = child.status();
            }
            if (aggregate == null) aggregate = own == null ? "IDLE" : own.status();
            return new SessionStatus(session.getId(), session.getParentSessionId(), session.getWorkspaceClusterId(),
                    own == null ? null : own.runId(), own == null ? "IDLE" : own.status(),
                    own == null || own.finalized(), own == null ? 0 : own.statusVersion(),
                    own != null && !own.finalized() || activeDescendants > 0, activeDescendants, aggregate,
                    own == null || own.startedAt() == null ? null
                            : own.startedAt().toInstant(java.time.ZoneOffset.UTC).toEpochMilli());
        }).toList();
        return new Snapshot(Instant.now().toString(), result);
    }

    static final org.springframework.jdbc.core.RowMapper<RunFact> RUN_MAPPER = (row, index) ->
            new RunFact(row.getString("session_id"), row.getString("run_id"), row.getString("status"),
                    row.getBoolean("finished"), row.getLong("latest_sequence"),
                    row.getObject("created_at", java.time.LocalDateTime.class));

    static void collect(String id, Map<String, List<String>> children, Set<String> visited) {
        var pending = new ArrayDeque<String>();
        pending.add(id);
        while (!pending.isEmpty()) {
            String next = pending.removeLast();
            if (!visited.add(next)) continue;
            pending.addAll(children.getOrDefault(next, List.of()));
        }
    }

    private static int priority(String status) {
        return switch (status) {
            case "UNKNOWN", "INTERRUPTED" -> 5;
            case "STOPPING" -> 4;
            case "RUNNING" -> 3;
            case "FAILED" -> 2;
            default -> 1;
        };
    }
}
