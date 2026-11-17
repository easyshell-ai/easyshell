package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** User goal state for analysis-only continuation; no cumulative budgets or automatic host execution. */
@Service
public class SessionGoalService {
    private static final Pattern MARKER = Pattern.compile("GOAL_STATUS\\s*[:：]\\s*(COMPLETE|CONTINUE|BLOCKED)",
            Pattern.CASE_INSENSITIVE);
    private static final String SYSTEM_IP = "system:goal";

    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final AiChatRuns runs;
    private final AiChatSubmissionService submissions;
    private final TransactionTemplate transaction;

    public SessionGoalService(JdbcTemplate jdbc, AiSessionAccess sessions, AiChatRuns runs,
            AiChatSubmissionService submissions, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.runs = runs;
        this.submissions = submissions;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record GoalView(String id, String sessionId, String objective, String state, String reason,
                           long version, String lastAuditedRunId, boolean autoContinue,
                           String createdAt, String updatedAt, String latestRunId,
                           String latestRunStatus, boolean latestRunFinalized, String nextAction) {}
    public record CreateRequest(String objective, Boolean autoContinue) {}
    public record ActionRequest(String action, String reason, Boolean autoContinue, long expectedVersion) {}

    public GoalView get(String sessionId, Long userId) {
        sessions.requireReadable(sessionId, userId);
        return view(sessionId);
    }

    public GoalView create(String sessionId, CreateRequest request, Long userId) {
        sessions.requireReadable(sessionId, userId);
        if (request == null || request.objective() == null || request.objective().isBlank())
            throw new BusinessException(400, "GOAL_OBJECTIVE_REQUIRED");
        String objective = request.objective().trim();
        if (objective.length() > 20_000) throw new BusinessException(400, "GOAL_OBJECTIVE_TOO_LARGE");
        String id = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        try {
            jdbc.update("INSERT INTO ai_session_goal(id,session_id,user_id,objective,state,version,auto_continue,"
                            + "created_at,updated_at) VALUES(?,?,?,?,'ACTIVE',1,?,?,?)",
                    id, sessionId, userId, objective, Boolean.TRUE.equals(request.autoContinue()), now, now);
        } catch (org.springframework.dao.DuplicateKeyException exists) {
            throw new BusinessException(409, "GOAL_ALREADY_EXISTS");
        }
        return view(sessionId);
    }

    public GoalView action(String sessionId, ActionRequest request, Long userId) {
        sessions.requireReadable(sessionId, userId);
        if (request == null || request.expectedVersion() < 1)
            throw new BusinessException(400, "GOAL_VERSION_REQUIRED");
        String action = request.action() == null ? "" : request.action().trim().toUpperCase(Locale.ROOT);
        if (!List.of("PAUSE", "RESUME", "COMPLETE", "BLOCK", "CONTINUE", "CONFIG").contains(action))
            throw new BusinessException(400, "GOAL_ACTION_INVALID");
        GoalRow row = row(sessionId);
        if (row == null) throw new BusinessException(404, "GOAL_NOT_FOUND");
        if (row.version() != request.expectedVersion()) throw new BusinessException(409, "GOAL_VERSION_CONFLICT");
        boolean auto = request.autoContinue() == null ? row.autoContinue() : request.autoContinue();
        String reason = request.reason() == null ? null : request.reason().trim();
        String state = switch (action) {
            case "PAUSE" -> "PAUSED";
            case "RESUME" -> "ACTIVE";
            case "COMPLETE" -> "COMPLETED";
            case "BLOCK" -> "BLOCKED";
            case "CONTINUE" -> "ACTIVE";
            default -> row.state();
        };
        int updated = jdbc.update("UPDATE ai_session_goal SET state=?,reason=?,auto_continue=?,version=version+1,"
                        + "updated_at=? WHERE session_id=? AND version=?",
                state, reason, auto, LocalDateTime.now(ZoneOffset.UTC), sessionId, row.version());
        if (updated != 1) throw new BusinessException(409, "GOAL_VERSION_CONFLICT");
        if ("CONTINUE".equals(action)) submitContinuation(row, false);
        return view(sessionId);
    }

    /** Pause wins over late auditor events; the auditor only observes finalized runs. */
    @Scheduled(fixedDelay = 20_000)
    public void auditActiveGoals() {
        List<GoalRow> goals = jdbc.query("SELECT * FROM ai_session_goal WHERE state='ACTIVE' "
                + "ORDER BY updated_at ASC LIMIT 20", (rs, n) -> row(rs));
        for (GoalRow goal : goals) {
            try {
                if (!goal.autoContinue()) continue;
                var latest = runs.latest(goal.sessionId());
                if (latest == null || !latest.finalized() || latest.runId().equals(goal.lastAuditedRunId())) continue;
                String status = latest.status();
                if ("FAILED".equals(status) || "INTERRUPTED".equals(status)) {
                    pause(goal, "最近运行失败，目标已暂停：" + safe(latest.error()));
                    continue;
                }
                if (!"COMPLETED".equals(status)) continue;
                String marker = marker(latest.content());
                jdbc.update("UPDATE ai_session_goal SET last_audited_run_id=?,updated_at=? WHERE id=?",
                        latest.runId(), LocalDateTime.now(ZoneOffset.UTC), goal.id());
                if ("COMPLETE".equals(marker)) {
                    finish(goal, "COMPLETED", "模型判断目标已完成");
                } else if ("BLOCKED".equals(marker)) {
                    finish(goal, "BLOCKED", "模型判断目标受阻，需要用户介入");
                } else if ("CONTINUE".equals(marker)) {
                    submitContinuation(goal, true);
                } else {
                    pause(goal, "目标状态未确认，等待用户继续");
                }
            } catch (RuntimeException ignored) {
                // Goal auditing is additive; a failure must not affect chat execution.
            }
        }
    }

    private void submitContinuation(GoalRow goal, boolean automatic) {
        var latest = runs.latest(goal.sessionId());
        if (latest != null && !latest.finalized()) return;
        String prompt = "继续推进当前会话目标：\n" + goal.objective()
                + "\n\n请基于会话已有结论继续分析或给出下一步。不要执行任何主机变更，不要扩大范围。"
                + "在最终答复末尾单独一行输出 GOAL_STATUS: COMPLETE、GOAL_STATUS: CONTINUE 或 GOAL_STATUS: BLOCKED。";
        AiChatRequest request = new AiChatRequest();
        request.setSessionId(goal.sessionId());
        request.setMessage(prompt);
        request.setExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        request.setEnableTools(false);
        String runId = latest == null ? "new" : latest.runId();
        submissions.submit(request, goal.userId(), "goal:" + goal.id() + ":" + runId, SYSTEM_IP);
    }

    private void pause(GoalRow goal, String reason) {
        jdbc.update("UPDATE ai_session_goal SET state='PAUSED',reason=?,version=version+1,updated_at=? "
                + "WHERE id=? AND state='ACTIVE'", reason, LocalDateTime.now(ZoneOffset.UTC), goal.id());
    }

    private void finish(GoalRow goal, String state, String reason) {
        jdbc.update("UPDATE ai_session_goal SET state=?,reason=?,version=version+1,updated_at=? "
                + "WHERE id=? AND state='ACTIVE'", state, reason, LocalDateTime.now(ZoneOffset.UTC), goal.id());
    }

    private GoalView view(String sessionId) {
        GoalRow row = row(sessionId);
        if (row == null) return null;
        var latest = runs.latest(sessionId);
        String next = switch (row.state()) {
            case "ACTIVE" -> latest != null && !latest.finalized() ? "WAITING_RUN" : "CONTINUE";
            case "PAUSED" -> "RESUME";
            case "BLOCKED" -> "USER_DECISION";
            default -> "NONE";
        };
        return new GoalView(row.id(), row.sessionId(), row.objective(), row.state(), row.reason(), row.version(),
                row.lastAuditedRunId(), row.autoContinue(), text(row.createdAt()), text(row.updatedAt()),
                latest == null ? null : latest.runId(), latest == null ? null : latest.status(),
                latest != null && latest.finalized(), next);
    }

    private GoalRow row(String sessionId) {
        List<GoalRow> rows = jdbc.query("SELECT * FROM ai_session_goal WHERE session_id=?",
                (rs, n) -> row(rs), sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private GoalRow row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new GoalRow(rs.getString("id"), rs.getString("session_id"), rs.getLong("user_id"),
                rs.getString("objective"), rs.getString("state"), rs.getString("reason"),
                rs.getLong("version"), rs.getString("last_audited_run_id"), rs.getBoolean("auto_continue"),
                rs.getTimestamp("created_at").toLocalDateTime(), rs.getTimestamp("updated_at").toLocalDateTime());
    }

    private static String marker(String content) {
        if (content == null) return null;
        Matcher matcher = MARKER.matcher(content);
        String last = null;
        while (matcher.find()) last = matcher.group(1).toUpperCase(Locale.ROOT);
        return last;
    }

    private static String safe(String value) { return value == null ? "" : value.substring(0, Math.min(300, value.length())); }
    private static String text(LocalDateTime value) { return value == null ? null : value.toString(); }
    private record GoalRow(String id, String sessionId, long userId, String objective, String state,
                           String reason, long version, String lastAuditedRunId, boolean autoContinue,
                           LocalDateTime createdAt, LocalDateTime updatedAt) { }
}
