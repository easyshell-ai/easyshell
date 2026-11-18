package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** Session working checklist; only the agent writes it, the UI is read-only. */
@Service
public class ChatSessionTodoService {
    private static final int MAX_TODOS = 50;
    private static final int MAX_TEXT = 1000;

    private final JdbcTemplate jdbc;
    private final AiSessionAccess sessions;
    private final TransactionTemplate transaction;

    public ChatSessionTodoService(JdbcTemplate jdbc, AiSessionAccess sessions,
            PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Item(String text, String state) { }
    public record TodoView(String id, String text, String state, int position, String createdAt, String updatedAt) { }

    public List<TodoView> list(String sessionId, Long userId) {
        sessions.requireReadable(sessionId, userId);
        return rows(sessionId);
    }

    public List<TodoView> replace(String sessionId, Long userId, List<Item> items) {
        sessions.requireReadable(sessionId, userId);
        List<Item> checked = items == null ? List.of() : items.stream().limit(MAX_TODOS).toList();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        transaction.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM ai_chat_session_todo WHERE session_id=?", sessionId);
            int position = 0;
            for (Item item : checked) {
                String text = item.text() == null ? "" : item.text().trim();
                if (text.isEmpty()) continue;
                if (text.length() > MAX_TEXT) throw new BusinessException(400, "SESSION_TODO_TEXT_TOO_LARGE");
                jdbc.update("INSERT INTO ai_chat_session_todo(id,session_id,user_id,todo_text,state,position_index,"
                                + "created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)",
                        UUID.randomUUID().toString(), sessionId, userId, text, normalizeState(item.state()),
                        position++, now, now);
            }
        });
        return rows(sessionId);
    }

    private List<TodoView> rows(String sessionId) {
        return jdbc.query("SELECT id,todo_text,state,position_index,created_at,updated_at FROM ai_chat_session_todo "
                        + "WHERE session_id=? ORDER BY position_index ASC, created_at ASC",
                (rs, n) -> new TodoView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getTimestamp(5).toLocalDateTime().toString(), rs.getTimestamp(6).toLocalDateTime().toString()),
                sessionId);
    }

    private static String normalizeState(String value) {
        String state = value == null ? "PENDING" : value.trim().toUpperCase(Locale.ROOT);
        return switch (state) {
            case "IN_PROGRESS", "INPROGRESS", "RUNNING" -> "IN_PROGRESS";
            case "COMPLETED", "DONE" -> "COMPLETED";
            case "CANCELLED", "CANCELED" -> "CANCELLED";
            default -> "PENDING";
        };
    }
}
