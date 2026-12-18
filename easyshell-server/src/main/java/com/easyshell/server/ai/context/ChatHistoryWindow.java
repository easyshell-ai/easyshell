package com.easyshell.server.ai.context;

import com.easyshell.server.ai.context.AiMessageContextRepository.Entry;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;

/** Newest-first display keys. The caller supplies the authorized revision and the full limit including lookahead. */
final class ChatHistoryWindow {
    record Row(Entry entry, Long ordinal) { }

    // Keep indexed equality alongside byte identity: database collations may fold case or ignore trailing spaces.
    private static final String SESSION = """
            %1$s.session_id=:session
              AND OCTET_LENGTH(%1$s.session_id)=OCTET_LENGTH(:session)
              AND CAST(%1$s.session_id AS BINARY(256))=CAST(:session AS BINARY(256))
            """;
    private static final String LOCAL = " FROM ai_chat_message m WHERE " + SESSION.formatted("m");
    private static final String MANAGED = """
             FROM ai_chat_context_entry e JOIN ai_chat_message m ON m.id=e.source_message_id
              AND OCTET_LENGTH(m.session_id)=OCTET_LENGTH(e.source_session_id)
              AND CAST(m.session_id AS BINARY(256))=CAST(e.source_session_id AS BINARY(256))
             WHERE e.revision=:revision AND %s
            """.formatted(SESSION.formatted("e"));
    private static final String LAST_RETAINED = """
            SELECT a.ordinal FROM ai_chat_context_entry a
             WHERE a.revision=:excludeRevision AND %s ORDER BY a.ordinal DESC LIMIT 1
            """.formatted(SESSION.formatted("a"));

    private final NamedParameterJdbcTemplate jdbc;

    ChatHistoryWindow(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    List<Row> entries(String session, Long revision, Long excludeRevision, Long beforeId, int limit) {
        if (limit < 0) throw new IllegalArgumentException("Negative history limit");
        boolean local = revision == null;
        var params = new MapSqlParameterSource("session", session).addValue("revision", revision)
                .addValue("excludeRevision", excludeRevision).addValue("id", beforeId).addValue("size", limit);
        String scope = (local ? LOCAL : MANAGED) + " AND m.role<>'system'";
        if (excludeRevision != null) {
            // A revert keeps a prefix. Every later mutation clears the restore pointer.
            var last = jdbc.queryForList(LAST_RETAINED, params, Long.class);
            if (!last.isEmpty()) {
                params.addValue("retained", last.get(0));
                scope += " AND e.ordinal>:retained";
            }
        }
        String before = beforeId == null ? "" : before(scope, params, local);
        String order = local ? " ORDER BY m.created_at DESC,m.id DESC" : " ORDER BY e.ordinal DESC";
        String columns = local ? "SELECT m.session_id,m.id" : "SELECT m.session_id,m.id,e.ordinal";
        return jdbc.query(columns + scope + before + order + " LIMIT :size", params, (rs, n) ->
                new Row(new Entry(rs.getString(1), rs.getLong(2)), local ? null : rs.getLong(3)));
    }

    // Resolve the cursor in exactly the same visible set as the page, including any reverted-suffix exclusion.
    private String before(String scope, MapSqlParameterSource params, boolean local) {
        if (!local) {
            var ordinals = jdbc.queryForList("SELECT e.ordinal" + scope + " AND e.source_message_id=:id", params, Long.class);
            if (ordinals.isEmpty()) throw changed();
            params.addValue("ordinal", ordinals.get(0));
            return " AND e.ordinal<:ordinal";
        }
        var dates = jdbc.queryForList("SELECT m.created_at" + scope + " AND m.id=:id", params, LocalDateTime.class);
        if (dates.isEmpty()) throw changed();
        if (dates.get(0) == null) return " AND m.created_at IS NULL AND m.id<:id";
        params.addValue("created", dates.get(0));
        return " AND (m.created_at<:created OR (m.created_at=:created AND m.id<:id) OR m.created_at IS NULL)";
    }

    boolean containsAssistant(String session, Long revision, long assistantId) {
        var params = new MapSqlParameterSource("session", session).addValue("revision", revision).addValue("id", assistantId);
        String scope = revision == null ? LOCAL + " AND m.id=:id" : MANAGED + " AND e.source_message_id=:id";
        return jdbc.queryForList("SELECT m.role" + scope, params, String.class).contains("assistant");
    }

    private static BusinessException changed() {
        return BusinessException.coded(409, "CHAT_CONTEXT_CHANGED");
    }
}
