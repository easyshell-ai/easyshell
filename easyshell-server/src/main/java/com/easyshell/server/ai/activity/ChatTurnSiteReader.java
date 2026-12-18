package com.easyshell.server.ai.activity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/** A terminal turn is visible only through its surviving local assistant message. */
@Component
final class ChatTurnSiteReader extends JdbcSiteReader {
    private static final String DOMAIN = "CHAT_TURN";
    private static final String PREFIX = "chat_turn";
    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED", "UNKNOWN");
    // A background investigation is started under a plan account, even across resumed attempts.
    private static final String OPERATOR =
            "CASE WHEN o.session_id IS NULL OR startup.turn_id<>t.id THEN t.user_id END";

    ChatTurnSiteReader(JdbcTemplate jdbc) {
        // Anchor the reference to the effective answer, never a session or a provider run key.
        super(jdbc, DOMAIN, PREFIX, """
                ai_chat_turn t
                JOIN ai_chat_session s ON s.id=t.session_id
                JOIN ai_chat_run_attempt a ON a.turn_id=t.id AND a.session_id=t.session_id
                JOIN ai_chat_message m ON m.id=a.assistant_message_id AND m.session_id=t.session_id
                LEFT JOIN ai_chat_context_state c ON c.session_id=s.id
                LEFT JOIN ai_ops_start o ON o.session_id=s.id
                LEFT JOIN ai_chat_run_attempt startup ON startup.run_id=o.run_id AND startup.session_id=s.id
                """, "m.id", "t.created_at", OPERATOR + " AS operator_id, t.status, t.finished_at");
    }

    @Override
    protected String condition() {
        // Like AiMessageContextService, use local history only before the first context mutation.
        // A removed or unbound latest attempt must never fall back to an older, visible attempt.
        return """
                t.status IN ('COMPLETED','FAILED','CANCELLED','UNKNOWN') AND t.active_run_id IS NULL
                AND t.created_at<=:asOf AND a.status=t.status AND a.attempt_no>0
                AND CAST(t.id AS BINARY(256))=CAST(a.turn_id AS BINARY(256))
                AND CAST(s.id AS BINARY(256))=CAST(t.session_id AS BINARY(256))
                AND CAST(s.id AS BINARY(256))=CAST(a.session_id AS BINARY(256))
                AND CAST(s.id AS BINARY(256))=CAST(m.session_id AS BINARY(256))
                AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt later
                                WHERE later.turn_id=t.id AND later.attempt_no>a.attempt_no)
                AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt duplicate_attempt
                                WHERE duplicate_attempt.session_id=s.id AND duplicate_attempt.assistant_message_id=m.id
                                AND duplicate_attempt.run_id<>a.run_id)
                AND m.id>0 AND CAST(m.role AS BINARY(64))=CAST('assistant' AS BINARY(64))
                AND m.tool_call_id IS NULL AND m.tool_name IS NULL
                AND s.archived_at IS NULL AND s.parent_session_id IS NULL
                AND s.workspace_cluster_id IS NULL AND s.resource_agent_id IS NULL
                AND c.branch_source_session_id IS NULL AND c.branch_from_message_id IS NULL AND c.branch_boundary IS NULL
                AND ((c.session_id IS NULL AND NOT EXISTS (
                        SELECT 1 FROM ai_chat_context_revision v WHERE v.session_id=s.id))
                    OR (CAST(c.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
                        AND EXISTS (SELECT 1 FROM ai_chat_context_entry x
                                    WHERE x.session_id=s.id AND x.revision=c.revision
                                    AND x.source_session_id=s.id AND x.source_message_id=m.id)
                        AND NOT EXISTS (SELECT 1 FROM ai_chat_context_entry x
                            LEFT JOIN ai_chat_message src ON src.id=x.source_message_id
                            WHERE x.session_id=s.id AND x.revision=c.revision
                              AND (src.id IS NULL OR CAST(x.source_session_id AS BINARY(256))<>CAST(s.id AS BINARY(256))
                                OR CAST(src.session_id AS BINARY(256))<>CAST(s.id AS BINARY(256))))))
                AND NOT EXISTS (SELECT 1 FROM host_security_scan hs WHERE hs.ai_session_id=s.id)
                AND NOT EXISTS (SELECT 1 FROM ai_chat_source_context src WHERE src.session_id=s.id)
                AND NOT EXISTS (SELECT 1 FROM ai_project_knowledge k
                                WHERE k.workspace_cluster_id=0 AND k.kind='NOTE' AND k.origin_session_id=s.id)
                AND NOT EXISTS (SELECT 1 FROM ai_chat_attachment f
                                WHERE f.session_id=s.id AND f.message_id IS NOT NULL)
                """;
    }

    @Override
    protected Map<String, String> filters() {
        return Map.of("operatorId", OPERATOR, "status", "t.status");
    }

    @Override protected Set<String> statuses() { return TERMINAL; }

    @Override
    protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        item.put("title", "Chat turn #" + row.getLong("site_id"));
        item.put("status", code(row.getString("status"), TERMINAL));
        long actor = row.getLong("operator_id");
        if (actor > 0) item.put("operatedBy", actor);
        String finished = time(row, "finished_at");
        if (finished != null) item.put("finishedAt", finished);
        else if (detail) {
            item.put("coverage", "PARTIAL");
            item.put("missing", Map.of("finishedAt", "NOT_RECORDED"));
        }
    }
}
