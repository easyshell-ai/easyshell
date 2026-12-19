package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Task;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** Read-only candidates. The caller still decodes and verifies the complete frozen provenance. */
@Component
class SessionApprovalQuery {
    private static final String H2_SESSION = """
            CASE WHEN t.provenance_json IS JSON OBJECT THEN (t.provenance_json FORMAT JSON)."sessionId" END
            """;
    private static final String QUERY = """
            SELECT id, name, source, risk_level, approval_status, created_at, created_by, provenance_json
            FROM task t
            WHERE (approval_status = 'pending'
                   OR (approval_status = 'expired' AND (created_at IS NULL OR created_at > ?)))
              AND %s
            ORDER BY created_at DESC, id DESC
            """;

    private final JdbcTemplate jdbc;
    private final boolean h2;

    SessionApprovalQuery(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.h2 = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "H2".equals(connection.getMetaData().getDatabaseProductName())));
    }

    String sessionPredicate(int count) {
        // H2 compares JSON strings directly. Binary comparison on MySQL also preserves trailing spaces.
        String parameter = h2 ? "CAST(? AS JSON)" : "CAST(? AS BINARY)";
        return (h2 ? H2_SESSION : "t.approval_session") + " IN ("
                + String.join(",", Collections.nCopies(count, parameter)) + ")";
    }

    List<Task> candidates(Set<String> sessions, LocalDateTime cutoff) {
        if (sessions.isEmpty()) return List.of();
        if (sessions.size() > AiChatReadScope.MAX_SESSIONS) throw new BusinessException(400, "CHAT_SNAPSHOT_SCOPE_TOO_LARGE");
        String sql = QUERY.formatted(sessionPredicate(sessions.size()));
        var args = new ArrayList<Object>(sessions.size() + 1);
        args.add(cutoff);
        args.addAll(sessions);
        return jdbc.query(sql, (rs, row) -> {
            var task = new Task();
            task.setId(rs.getString("id"));
            task.setName(rs.getString("name"));
            task.setSource(rs.getString("source"));
            task.setRiskLevel(rs.getString("risk_level"));
            task.setApprovalStatus(rs.getString("approval_status"));
            task.setCreatedAt(rs.getObject("created_at", LocalDateTime.class));
            task.setCreatedBy(rs.getObject("created_by", Long.class));
            task.setProvenanceJson(rs.getString("provenance_json"));
            return task;
        }, args.toArray());
    }
}
