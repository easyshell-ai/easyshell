package com.easyshell.server.ai.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * Read-only projection of chat lifecycle facts. A new turn is authoritative for user-visible
 * running/waiting/finished state; sessions created before the turn table fall back to the
 * persisted run snapshot. User work lifecycle is still separate: a completed turn does not
 * close user work.
 */
@Service
@RequiredArgsConstructor
public class WorkspaceStatusService {
    private final LiteUserAccess users;
    private final AiChatSessionRepository sessions;
    private final JdbcTemplate jdbc;
    private final ChatTurnService turns;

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
                                Long startedAtEpochMs, String turnId, String turnStatus) {}
    public record Snapshot(String serverTime, List<SessionStatus> sessions) {}

    public Snapshot snapshot(Authentication authentication) {
        users.requireActive(authentication); // Before either query; no owner/resource-generation filtering on reads.
        var catalog = sessions.findAll();
        var facts = jdbc.query(RUN_FACTS, RUN_MAPPER);
        Map<String, RunFact> bySession = new HashMap<>();
        facts.forEach(fact -> bySession.put(fact.sessionId(), fact));
        Map<String, ChatTurnService.Turn> turnBySession = turns.latestBySession();
        Map<String, Projection> projections = new HashMap<>();
        catalog.forEach(session -> projections.put(session.getId(),
                project(bySession.get(session.getId()), turnBySession.get(session.getId()))));
        Map<String, List<String>> children = new HashMap<>();
        catalog.forEach(session -> {
            if (session.getParentSessionId() != null)
                children.computeIfAbsent(session.getParentSessionId(), ignored -> new ArrayList<>()).add(session.getId());
        });
        var result = catalog.stream().map(session -> {
            Projection own = projections.get(session.getId());
            Set<String> descendants = new HashSet<>();
            collect(session.getId(), children, descendants);
            descendants.remove(session.getId());
            int activeDescendants = (int) descendants.stream().map(projections::get).filter(Objects::nonNull)
                    .filter(Projection::active).count();
            String aggregate = own.active() ? own.runStatus() : null;
            for (String id : descendants) {
                Projection child = projections.get(id);
                if (child != null && child.active() && (aggregate == null || priority(child.runStatus()) > priority(aggregate)))
                    aggregate = child.runStatus();
            }
            if (aggregate == null) aggregate = own.runStatus();
            return new SessionStatus(session.getId(), session.getParentSessionId(), session.getWorkspaceClusterId(),
                    own.runId(), own.runStatus(), own.finalized(), own.statusVersion(),
                    own.active() || activeDescendants > 0,
                    activeDescendants, aggregate, own.startedAtEpochMs(), own.turnId(), own.turnStatus());
        }).toList();
        return new Snapshot(Instant.now().toString(), result);
    }

    private static Projection project(RunFact fact, ChatTurnService.Turn turn) {
        if (turn != null) {
            String status = switch (turn.status()) {
                case "WAITING_APPROVAL", "WAITING_QUESTION" -> "WAITING_INPUT";
                case "RESUMING" -> "RUNNING";
                default -> turn.status();
            };
            boolean finalized = turn.terminal();
            String runId = turn.activeRunId() != null ? turn.activeRunId()
                    : fact == null ? null : fact.runId();
            long version = fact == null ? 0 : fact.statusVersion();
            Long started = fact != null && fact.startedAt() != null
                    ? StorageTime.instant(fact.startedAt()).toEpochMilli()
                    : turn.createdAt() == null ? null
                    : StorageTime.instant(turn.createdAt()).toEpochMilli();
            return new Projection(runId, status, finalized, version, !finalized, started,
                    turn.id(), turn.status());
        }
        if (fact == null) return new Projection(null, "IDLE", true, 0, false, null, null, null);
        return new Projection(fact.runId(), fact.status(), fact.finalized(), fact.statusVersion(),
                !fact.finalized(), fact.startedAt() == null ? null
                : StorageTime.instant(fact.startedAt()).toEpochMilli(), null, null);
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

    private record Projection(String runId, String runStatus, boolean finalized,
                              long statusVersion, boolean active, Long startedAtEpochMs,
                              String turnId, String turnStatus) { }
}
