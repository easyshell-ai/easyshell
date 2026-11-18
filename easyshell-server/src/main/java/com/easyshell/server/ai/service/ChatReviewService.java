package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Manual evidence review. AI "clean" never becomes a task result. */
@Service
public class ChatReviewService {
    private static final Pattern TASK_ID = Pattern.compile("task_[a-f0-9]{16}");
    private static final int MAX_TASKS = 20;

    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final AiChatRuns runs;

    public ChatReviewService(JdbcTemplate jdbc, AiSessionAccess sessions, AiChatRuns runs) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.runs = runs;
    }

    public record Evidence(String kind, String ref, String state, String summary) { }
    public record HostResult(String agentId, String status, Integer exitCode, String output) { }
    public record TaskView(String taskId, String name, String state, int total, int success, int failed,
                           String scriptPreview, List<HostResult> hosts) { }
    public record ReviewView(String sessionId, String manifestHash, List<Evidence> evidence,
                             String reviewState, String note, Long reviewer, String reviewedAt,
                             boolean outdated, String latestRunId, String latestRunStatus,
                             String runContent, List<TaskView> tasks) { }
    public record Decision(String manifestHash, String state, String note) { }

    public ReviewView review(String sessionId, Long userId) {
        sessions.requireReadable(sessionId, userId);
        return build(sessionId);
    }

    public ReviewView decide(String sessionId, Decision decision, Long userId) {
        sessions.requireReadable(sessionId, userId);
        if (decision == null || decision.manifestHash() == null || decision.manifestHash().isBlank())
            throw new BusinessException(400, "REVIEW_MANIFEST_REQUIRED");
        String state = decision.state() == null ? "" : decision.state().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("ACCEPTED", "NEEDS_ACTION").contains(state))
            throw new BusinessException(400, "REVIEW_STATE_INVALID");
        String note = decision.note() == null ? null : decision.note().trim();
        if (note != null && note.length() > 2000) throw new BusinessException(400, "REVIEW_NOTE_TOO_LARGE");
        ReviewView current = build(sessionId);
        if (!current.manifestHash().equals(decision.manifestHash()))
            throw new BusinessException(409, "REVIEW_EVIDENCE_CHANGED");
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        try {
            jdbc.update("INSERT INTO ai_chat_review(id,session_id,manifest_hash,state,note,reviewer,created_at,updated_at) "
                            + "VALUES(?,?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(), sessionId, current.manifestHash(), state, note, userId, now, now);
        } catch (org.springframework.dao.DuplicateKeyException existing) {
            jdbc.update("UPDATE ai_chat_review SET manifest_hash=?,state=?,note=?,reviewer=?,updated_at=? "
                    + "WHERE session_id=?", current.manifestHash(), state, note, userId, now, sessionId);
        }
        return build(sessionId);
    }

    private ReviewView build(String sessionId) {
        var latest = runs.latest(sessionId);
        List<String> facts = new ArrayList<>();
        List<Evidence> evidence = new ArrayList<>();
        String runId = latest == null ? null : latest.runId();
        String status = latest == null ? "NONE" : latest.status();
        String runContent = latest == null || latest.content() == null ? null
                : latest.content().substring(0, Math.min(4000, latest.content().length()));
        facts.add("run:" + runId + ":" + status + ":" + (latest != null && latest.finalized()));
        facts.add("runContent:" + (runContent == null ? 0 : sha256(runContent)));
        evidence.add(new Evidence("RUN", runId == null ? "-" : runId, status,
                latest == null ? "尚无运行记录" : latest.finalized() ? "运行已终结" : "运行未终结"));
        Long messageCount = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message WHERE session_id=?",
                Long.class, sessionId);
        Long maxMessage = jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM ai_chat_message WHERE session_id=?",
                Long.class, sessionId);
        facts.add("messages:" + messageCount + ":" + maxMessage);
        evidence.add(new Evidence("MESSAGES", String.valueOf(maxMessage), "RECORDED", "消息 " + messageCount + " 条"));
        var trace = jdbc.query("SELECT id,tool_name,tool_result FROM ai_iteration_message WHERE session_id=? "
                + "ORDER BY id DESC LIMIT 60", (rs, n) -> new String[]{String.valueOf(rs.getLong(1)),
                rs.getString(2), rs.getString(3)}, sessionId);
        Set<String> taskIds = new LinkedHashSet<>();
        for (var row : trace) {
            if (row[2] != null) {
                Matcher matcher = TASK_ID.matcher(row[2]);
                while (matcher.find() && taskIds.size() < MAX_TASKS) taskIds.add(matcher.group());
            }
        }
        for (var row : trace) facts.add("trace:" + row[0] + ":" + row[1]);
        List<TaskView> tasks = new ArrayList<>();
        for (String taskId : taskIds) {
            var task = jdbc.query("SELECT name,status,total_count,success_count,failed_count,script_content FROM task WHERE id=?",
                    rs -> rs.next() ? new Object[]{rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                            rs.getInt(5), rs.getString(6)} : null, taskId);
            if (task == null) {
                evidence.add(new Evidence("TASK", taskId, "MISSING", "任务记录不存在"));
                facts.add("task:" + taskId + ":MISSING");
                continue;
            }
            String taskState = taskState((Integer) task[1]);
            String name = (String) task[0];
            String script = task[5] == null ? "" : (String) task[5];
            String scriptPreview = script.substring(0, Math.min(500, script.length()));
            List<HostResult> hosts = jdbc.query("SELECT agent_id,status,exit_code,output FROM job WHERE task_id=? "
                            + "ORDER BY agent_id LIMIT 50",
                    (rs, n) -> new HostResult(rs.getString(1), hostState(rs.getInt(2)), (Integer) rs.getObject(3),
                            rs.getString(4) == null ? null : rs.getString(4).substring(0,
                                    Math.min(2000, rs.getString(4).length()))), taskId);
            tasks.add(new TaskView(taskId, name, taskState, (Integer) task[2], (Integer) task[3],
                    (Integer) task[4], scriptPreview, hosts));
            evidence.add(new Evidence("TASK", taskId, taskState,
                    (name == null ? "" : name + " · ") + "成功 " + task[3] + " / 失败 " + task[4] + " / 总数 " + task[2]));
            facts.add("task:" + taskId + ":" + taskState + ":" + task[2] + ":" + task[3] + ":" + task[4]
                    + ":" + name + ":" + script);
            for (HostResult host : hosts) facts.add("host:" + taskId + ":" + host.agentId() + ":" + host.status()
                    + ":" + host.exitCode());
        }
        String hash = sha256(String.join("\n", facts));
        var stored = jdbc.query("SELECT manifest_hash,state,note,reviewer,updated_at FROM ai_chat_review "
                + "WHERE session_id=?", rs -> rs.next() ? new Object[]{rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getObject(4), rs.getTimestamp(5)} : null, sessionId);
        return new ReviewView(sessionId, hash, evidence,
                stored == null ? null : (String) stored[1],
                stored == null ? null : (String) stored[2],
                stored == null ? null : (Long) stored[3],
                stored == null || stored[4] == null ? null : ((java.sql.Timestamp) stored[4]).toLocalDateTime().toString(),
                stored != null && !hash.equals(stored[0]), runId, status, runContent, tasks);
    }

    private static String taskState(int status) {
        return switch (status) {
            case 0 -> "PENDING";
            case 1 -> "RUNNING";
            case 2 -> "SUCCESS";
            case 3 -> "PARTIAL";
            case 4 -> "FAILED";
            case 5 -> "CANCELLED";
            case 6 -> "PENDING_CONFIRMATION";
            default -> "UNKNOWN";
        };
    }

    private static String hostState(int status) {
        return switch (status) {
            case 0 -> "PENDING";
            case 1 -> "RUNNING";
            case 2 -> "SUCCESS";
            case 3 -> "FAILED";
            default -> "UNKNOWN";
        };
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
