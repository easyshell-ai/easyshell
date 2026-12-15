package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.time.StorageTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** Per-run timing/token facts; never invents cache or price data the provider did not report. */
@Service
public class ChatRunStatsService {
    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;

    public ChatRunStatsService(JdbcTemplate jdbc, AiSessionAccess sessions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
    }

    public record StatsView(String runId, String sessionId, String status, String startedAt,
                            String finishedAt, Long elapsedMs, Long firstTokenMs, Long modelTimeMs,
                            Long toolTimeMs, int steps, Long inputTokens, Long outputTokens,
                            Long cachedTokens, Long costMicrousd, int unknownUsageCalls) { }

    public void record(String runId, String sessionId, String status, long startedAtMs, long finishedAtMs,
                       Long firstTokenMs, Long modelTimeMs, Long toolTimeMs, int steps) {
        try {
            var start = Instant.ofEpochMilli(startedAtMs);
            var end = Instant.ofEpochMilli(finishedAtMs);
            // Usage records are UTC DATETIME; run statistics use session TIMESTAMP.
            var usage = jdbc.query("SELECT outcome,input_tokens,output_tokens FROM ai_chat_actual_usage "
                            + "WHERE session_id=? AND started_at>=? AND started_at<=?",
                    (rs, n) -> new Object[]{rs.getString(1), rs.getObject(2), rs.getObject(3)},
                    sessionId, LocalDateTime.ofInstant(start, ZoneOffset.UTC), LocalDateTime.ofInstant(end, ZoneOffset.UTC));
            long input = 0, output = 0;
            int reported = 0, unknown = 0;
            for (Object[] row : usage) {
                if (!"REPORTED".equals(row[0])) { unknown++; continue; }
                input += ((Number) row[1]).longValue();
                output += ((Number) row[2]).longValue();
                reported++;
            }
            Long inputTokens = reported == 0 ? null : input;
            Long outputTokens = reported == 0 ? null : output;
            jdbc.update("DELETE FROM ai_chat_run_stats WHERE run_id=?", runId);
            jdbc.update("INSERT INTO ai_chat_run_stats(run_id,session_id,status,started_at,finished_at,elapsed_ms,"
                            + "first_token_ms,model_time_ms,tool_time_ms,steps,input_tokens,output_tokens,updated_at) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    runId, sessionId, status, StorageTime.encode(start), StorageTime.encode(end),
                    Math.max(0, finishedAtMs - startedAtMs),
                    firstTokenMs, modelTimeMs, toolTimeMs, steps, inputTokens, outputTokens,
                    StorageTime.now());
            if (unknown > 0) {
                // The view reports coverage separately; never turn missing usage into zero.
            }
        } catch (RuntimeException ignored) {
            // Stats are additive; a bookkeeping failure must not change run outcome.
        }
    }

    public StatsView latest(String sessionId, Long userId) {
        sessions.requireReadable(sessionId, userId);
        List<StatsView> rows = jdbc.query("SELECT run_id,session_id,status,started_at,finished_at,elapsed_ms,"
                        + "first_token_ms,model_time_ms,tool_time_ms,steps,input_tokens,output_tokens,"
                        + "cached_tokens,cost_microusd FROM ai_chat_run_stats WHERE session_id=? "
                        + "ORDER BY started_at DESC LIMIT 1",
                (rs, n) -> new StatsView(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant().toString(),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant().toString(),
                        (Long) rs.getObject(6), (Long) rs.getObject(7), (Long) rs.getObject(8),
                        (Long) rs.getObject(9), rs.getInt(10), (Long) rs.getObject(11),
                        (Long) rs.getObject(12), (Long) rs.getObject(13), (Long) rs.getObject(14), 0),
                sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
