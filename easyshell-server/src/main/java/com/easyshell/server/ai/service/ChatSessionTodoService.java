package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;

/** Session working checklist; only the agent writes it, the UI is read-only. */
@Service
public class ChatSessionTodoService {
    static final int MAX_TODOS = 50;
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
        return replace(sessionId, userId, items, null);
    }

    List<TodoView> replace(String sessionId, Long userId, List<Item> items, NotebookWrites.Claim claim) {
        if (claim == null) sessions.requireReadable(sessionId, userId);
        if (items == null || items.size() > MAX_TODOS) throw BusinessException.coded(400, "SESSION_TODO_LIST_INVALID");
        var validated = new ArrayList<Item>(items.size());
        for (var item : items) {
            if (item == null) throw BusinessException.coded(400, "SESSION_TODO_ITEM_INVALID");
            if (item.text() == null || item.text().isBlank()) throw BusinessException.coded(400, "SESSION_TODO_TEXT_REQUIRED");
            if (item.text().trim().length() > MAX_TEXT) throw BusinessException.coded(400, "SESSION_TODO_TEXT_TOO_LARGE");
            validated.add(new Item(item.text().trim(), normalizeState(item.state())));
        }
        LocalDateTime now = LocalDateTime.now();
        return transaction.execute(status -> {
            if (claim != null) claim.admit();
            jdbc.update("DELETE FROM ai_chat_session_todo WHERE session_id=?", sessionId);
            int position = 0;
            for (Item item : validated) {
                jdbc.update("INSERT INTO ai_chat_session_todo(id,session_id,user_id,todo_text,state,position_index,"
                                + "created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)",
                        UUID.randomUUID().toString(), sessionId, userId, item.text(), item.state(),
                        position++, now, now);
            }
            var saved = rows(sessionId);
            if (claim != null) claim.replaced(saved);
            return saved;
        });
    }

    private List<TodoView> rows(String sessionId) {
        return jdbc.query("SELECT id,todo_text,state,position_index,created_at,updated_at FROM ai_chat_session_todo "
                        + "WHERE session_id=? ORDER BY position_index ASC, created_at ASC",
                (rs, n) -> new TodoView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getTimestamp(5).toInstant().toString(), rs.getTimestamp(6).toInstant().toString()),
                sessionId);
    }

    private static String normalizeState(String value) {
        String state = value == null ? "PENDING" : value.trim().toUpperCase(Locale.ROOT);
        return switch (state) {
            case "IN_PROGRESS", "INPROGRESS", "RUNNING" -> "IN_PROGRESS";
            case "COMPLETED", "DONE" -> "COMPLETED";
            case "CANCELLED", "CANCELED" -> "CANCELLED";
            case "PENDING" -> "PENDING";
            default -> throw BusinessException.coded(400, "SESSION_TODO_ITEM_INVALID");
        };
    }
}
