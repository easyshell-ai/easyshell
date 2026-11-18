package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Task approvals referenced by this session's tool trace, for the Shell column. */
@Service
public class SessionApprovalHistoryService {
    private static final Pattern TASK_ID = Pattern.compile("task_[a-f0-9]{16}");
    private static final int MAX_TASKS = 100;

    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;

    public SessionApprovalHistoryService(JdbcTemplate jdbc, AiSessionAccess sessions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
    }

    public record ApprovalView(String taskId, String name, String state, String approvalStatus,
                               String riskLevel, String createdAt) { }

    public List<ApprovalView> list(String sessionId, Long userId) {
        sessions.requireReadable(sessionId, userId);
        Set<String> ids = new LinkedHashSet<>();
        jdbc.query("SELECT tool_result FROM ai_iteration_message WHERE session_id=? AND tool_result IS NOT NULL "
                + "ORDER BY id DESC LIMIT 500", rs -> {
            String value = rs.getString(1);
            Matcher matcher = TASK_ID.matcher(value == null ? "" : value);
            while (matcher.find() && ids.size() < MAX_TASKS) ids.add(matcher.group());
        }, sessionId);
        if (ids.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        return jdbc.query("SELECT id,name,status,approval_status,risk_level,created_at FROM task WHERE id IN ("
                        + placeholders + ") ORDER BY created_at DESC LIMIT " + MAX_TASKS,
                (rs, n) -> new ApprovalView(rs.getString(1), rs.getString(2),
                        taskState(rs.getInt(3)), rs.getString(4), rs.getString(5),
                        rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toLocalDateTime().toString()),
                ids.toArray());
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
}
