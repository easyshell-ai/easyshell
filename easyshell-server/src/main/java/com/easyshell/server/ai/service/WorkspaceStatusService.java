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
            SELECT r.session_id, r.run_id, r.status, r.finished, r.latest_sequence, r.created_at,
                   CASE WHEN r.status='WAITING_INPUT' AND r.finished=TRUE THEN EXISTS (
                       SELECT 1 FROM ai_chat_question q JOIN ai_chat_continuation c
                         ON c.wait_ref=q.id AND c.session_id=q.session_id AND c.suspended_run_id=q.run_id
                       WHERE q.session_id=r.session_id AND q.run_id=r.run_id AND q.requested_by=s.user_id
                         AND q.request_type='ASK' AND q.state='PENDING' AND c.state='WAITING'
                         AND c.loop_kind='MAIN' AND c.wait_kind='QUESTION' AND c.pending_tool_name='askUser'
                   ) ELSE FALSE END AS pending_ask
            FROM ai_chat_session s
            JOIN ai_chat_run_snapshot r ON r.run_order = (
              SELECT x.run_order
              FROM ai_chat_run_snapshot x WHERE x.session_id = s.id
              ORDER BY x.finished ASC, x.created_at DESC, x.run_order DESC LIMIT 1
            )
            """;

    // API finalized is the persisted finished column, not inferred from status or events_json.
    public record RunFact(String sessionId, String runId, String status, boolean finalized, long statusVersion,
                          java.time.LocalDateTime startedAt, boolean pendingAsk) {}
    public record SessionStatus(String sessionId, String parentSessionId, Long workspaceClusterId,
                                String runId, String runStatus, boolean finalized, long statusVersion,
                                boolean active, int activeDescendantCount, String aggregateRunStatus,
                                Long startedAtEpochMs, String turnId, String turnStatus, boolean pendingAsk) {}
    public record Snapshot(String serverTime, List<SessionStatus> sessions) {}

    public Snapshot snapshot(Authentication authentication) {
        var actor = users.requireActive(authentication);
        var catalog = sessions.findAll();
        var facts = jdbc.query(RUN_FACTS, RUN_MAPPER);
        Map<String, RunFact> bySession = new HashMap<>();
        facts.forEach(fact -> bySession.put(fact.sessionId(), fact));
        Map<String, ChatTurnService.Turn> turnBySession = turns.latestBySession();
        Map<String, Projection> projections = new HashMap<>();
        catalog.forEach(session -> projections.put(session.getId(),
                project(bySession.get(session.getId()), turnBySession.get(session.getId()))));
        Map<String, String> parents = new HashMap<>();
        catalog.forEach(session -> parents.put(session.getId(), session.getParentSessionId()));
        var totals = new ChatSessionGraph(parents).rollUp(id -> Activity.of(projections.get(id)), Activity::plus);
        var result = catalog.stream().map(session -> {
            Projection own = projections.get(session.getId());
            RunFact fact = bySession.get(session.getId());
            boolean pendingAsk = Objects.equals(actor.getId(), session.getUserId()) && fact != null
                    && fact.pendingAsk() && fact.runId().equals(own.runId()) && "WAITING_QUESTION".equals(own.turnStatus());
            Activity total = totals.get(session.getId());
            int activeDescendants = total.count() - (own.active() ? 1 : 0);
            String aggregate = total.status();
            if (aggregate == null || (own.active() && priority(own.runStatus()) == priority(aggregate))) {
                aggregate = own.runStatus();
            }
            return new SessionStatus(session.getId(), session.getParentSessionId(), session.getWorkspaceClusterId(),
                    own.runId(), own.runStatus(), own.finalized(), own.statusVersion(),
                    own.active() || activeDescendants > 0,
                    activeDescendants, aggregate, own.startedAtEpochMs(), own.turnId(), own.turnStatus(), pendingAsk);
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
                    row.getObject("created_at", java.time.LocalDateTime.class), row.getBoolean("pending_ask"));

    private record Activity(int count, String status) {
        static Activity of(Projection projection) {
            return projection.active() ? new Activity(1, projection.runStatus()) : new Activity(0, null);
        }

        Activity plus(Activity other) {
            if (other.count == 0) return this;
            if (count == 0) return other;
            return new Activity(count + other.count, priority(status) >= priority(other.status) ? status : other.status);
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
