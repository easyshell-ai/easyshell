package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/** Searches the user's own conversation titles and visible AI/user message text. */
@Service
public class ChatSessionSearchService {
    private static final int MAX_QUERY = 100;
    private static final int MAX_RESULTS = 20;
    private static final String VISIBLE = """
            m.role IN ('user','assistant') AND NOT EXISTS (
                SELECT 1 FROM ai_chat_input i WHERE i.message_id=m.id AND i.delivery='DIRECT'
                  AND i.input_kind NOT IN ('CHAT','REVIEW'))
            """;

    private final JdbcTemplate jdbc;
    private final SensitiveDataFilter filter;

    public ChatSessionSearchService(JdbcTemplate jdbc, SensitiveDataFilter filter) {
        this.jdbc = jdbc;
        this.filter = filter;
    }

    public record Result(String sessionId, String title, boolean titlePending, String snippet, String updatedAt, boolean archived) { }

    public List<Result> search(String query, Long userId) {
        if (userId == null) return List.of();
        String term = query == null ? "" : query.trim();
        if (term.isEmpty()) return List.of();
        if (term.length() > MAX_QUERY) term = term.substring(0, MAX_QUERY);
        String like = "%" + term + "%";
        return jdbc.query("""
                SELECT s.id, s.title, s.title_pending, s.updated_at, s.archived_at,
                       (SELECT SUBSTRING(m.content, GREATEST(LOCATE(LOWER(?), LOWER(m.content)) - 60, 1), 220)
                          FROM ai_chat_message m
                         WHERE m.session_id = s.id
                           AND %s
                           AND LOWER(m.content) LIKE LOWER(?)
                         ORDER BY m.id DESC LIMIT 1) AS snippet
                  FROM ai_chat_session s
                 WHERE s.user_id = ?
                   AND s.parent_session_id IS NULL
                   AND NOT EXISTS (SELECT 1 FROM host_security_scan hs
                                    WHERE hs.ai_session_id = s.id)
                   AND ((s.title_pending=FALSE AND LOWER(s.title) LIKE LOWER(?))
                        OR EXISTS (SELECT 1 FROM ai_chat_message m
                                    WHERE m.session_id = s.id
                                      AND %s
                                      AND LOWER(m.content) LIKE LOWER(?)))
                 ORDER BY s.updated_at DESC
                 LIMIT %d
                """.formatted(VISIBLE, VISIBLE, MAX_RESULTS),
                (rs, row) -> {
                    String snippet = rs.getString("snippet");
                    return new Result(rs.getString("id"), filter.filter(rs.getString("title")),
                            rs.getBoolean("title_pending"),
                            snippet == null ? null : filter.filter(snippet.replaceAll("\\s+", " ").trim()),
                            rs.getTimestamp("updated_at") == null ? null
                                    : rs.getTimestamp("updated_at").toInstant().toString(),
                            rs.getTimestamp("archived_at") != null);
                }, term, like, userId, like, like);
    }
}
