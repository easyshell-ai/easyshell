package com.easyshell.server.ai.action;

import com.easyshell.server.ai.action.BusinessDraft.DraftFields;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** The same source proof is required at publication, display, edit and confirmation. */
@Component
@RequiredArgsConstructor
class DraftPublication {
    private final JdbcTemplate jdbc;

    record Row(String id, long version, String type, DraftFields fields, DraftTargets.Snapshot targets,
               boolean stale, Long businessId, String digest, String session, String turn, String run) {}

    private static final String SOURCE = """
            SELECT d.*, h.message_digest, q.content
            FROM ai_chat_business_draft d
            JOIN ai_chat_human_turn h ON h.run_id=d.run_id AND h.message_id=d.user_message_id
                AND h.session_id=d.session_id AND h.turn_id=d.turn_id AND h.actor_id=d.actor_id
                AND h.submission_digest=d.submission_digest
            JOIN ai_chat_submission k ON k.run_id=h.run_id AND k.user_id=h.actor_id AND k.session_id=h.session_id
                AND k.key_digest=h.submission_digest AND k.request_digest=h.request_digest AND k.state='ASSOCIATED'
            JOIN ai_chat_run_snapshot r ON r.run_id=h.run_id AND r.session_id=h.session_id AND r.run_order=h.run_order
            JOIN ai_chat_run_attempt a ON a.run_id=h.run_id AND a.session_id=h.session_id
                AND a.turn_id=h.turn_id AND a.attempt_no=1
            JOIN ai_chat_turn t ON t.id=h.turn_id AND t.session_id=h.session_id AND t.user_id=h.actor_id
            JOIN ai_chat_session s ON s.id=h.session_id AND s.user_id=h.actor_id
            JOIN sys_user u ON u.id=h.actor_id AND u.status=1
            JOIN ai_chat_message q ON q.id=d.user_message_id AND q.session_id=s.id
            JOIN ai_chat_message m ON m.id=d.assistant_message_id AND m.session_id=s.id
            LEFT JOIN ai_chat_context_state c ON c.session_id=s.id
            """;

    private static final String ORIGINAL = """
            WHERE d.actor_id=? AND s.parent_session_id IS NULL AND s.archived_at IS NULL AND s.review_incident_ref IS NULL
              AND q.role='user' AND q.tool_call_id IS NULL AND q.tool_name IS NULL
              AND q.process_data='{"executionMode":"BUILD"}' AND m.id>q.id
              AND m.role='assistant' AND m.tool_call_id IS NULL AND m.tool_name IS NULL
              AND k.created_at<=r.created_at
              AND NOT EXISTS (SELECT 1 FROM ai_chat_submission x WHERE x.run_id=h.run_id
                              AND (x.user_id<>k.user_id OR x.key_digest<>k.key_digest))
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt x WHERE x.turn_id=h.turn_id AND x.attempt_no<>1)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt x WHERE x.session_id=s.id
                              AND x.assistant_message_id=m.id AND x.run_id<>h.run_id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_message x WHERE x.session_id=s.id
                              AND x.role='user' AND x.id>q.id AND x.id<m.id)
              AND NOT EXISTS (SELECT 1 FROM ai_ops_start o WHERE o.session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_ops_incident i WHERE i.session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM host_security_scan v WHERE v.ai_session_id=s.id OR v.active_session_id=s.id)
              AND NOT EXISTS (SELECT 1 FROM ai_chat_scan_action v WHERE v.investigation_session_id=s.id)
              AND c.branch_source_session_id IS NULL AND c.branch_from_message_id IS NULL AND c.branch_boundary IS NULL
              AND ((c.session_id IS NULL AND h.context_revision IS NULL
                    AND NOT EXISTS (SELECT 1 FROM ai_chat_context_revision v WHERE v.session_id=s.id))
                OR (c.revision>=COALESCE(h.context_revision,0)
                    AND EXISTS (SELECT 1 FROM ai_chat_context_revision v WHERE v.session_id=s.id
                                AND v.revision=0 AND v.operation='INITIAL')
                    AND EXISTS (SELECT 1 FROM ai_chat_context_entry x JOIN ai_chat_context_entry y
                                 ON y.session_id=x.session_id AND y.revision=x.revision AND y.ordinal>x.ordinal
                                 WHERE x.session_id=s.id AND x.revision=c.revision
                                   AND x.source_message_id=q.id AND y.source_message_id=m.id
                                   AND CAST(x.source_session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
                                   AND CAST(y.source_session_id AS BINARY(256))=CAST(s.id AS BINARY(256)))))
              AND CAST(d.submission_digest AS BINARY(64))=CAST(h.submission_digest AS BINARY(64))
              AND CAST(k.key_digest AS BINARY(64))=CAST(h.submission_digest AS BINARY(64))
              AND CAST(k.request_digest AS BINARY(64))=CAST(h.request_digest AS BINARY(64))
              AND CAST(d.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(h.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(k.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(a.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(t.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(r.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(q.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(m.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(d.turn_id AS BINARY(256))=CAST(t.id AS BINARY(256))
              AND CAST(h.turn_id AS BINARY(256))=CAST(t.id AS BINARY(256))
              AND CAST(a.turn_id AS BINARY(256))=CAST(t.id AS BINARY(256))
              AND CAST(d.run_id AS BINARY(256))=CAST(h.run_id AS BINARY(256))
              AND CAST(k.run_id AS BINARY(256))=CAST(h.run_id AS BINARY(256))
              AND CAST(r.run_id AS BINARY(256))=CAST(h.run_id AS BINARY(256))
              AND CAST(a.run_id AS BINARY(256))=CAST(h.run_id AS BINARY(256))
            """;

    private static final String ORIGINAL_RUNNING = """
            a.status='RUNNING' AND a.finished_at IS NULL AND t.status='RUNNING' AND t.finished_at IS NULL
              AND CAST(t.active_run_id AS BINARY(256))=CAST(h.run_id AS BINARY(256))
            """;

    // The snapshot is terminal before SSE completes. The synchronous run-ended listener projects
    // COMPLETED onto the attempt and turn just afterwards; never admit a different active attempt.
    private static final String PUBLISHED = SOURCE + """
            JOIN ai_chat_evidence_ref e ON e.message_id=m.id AND e.user_id=d.actor_id
              AND e.kind='FORM' AND e.answer_final=TRUE
              AND CAST(e.card_json AS BINARY(256))=CAST(CONCAT('{"id":"',d.draft_id,'"}') AS BINARY(256))
              AND CAST(e.session_id AS BINARY(256))=CAST(s.id AS BINARY(256))
              AND CAST(e.run_id AS BINARY(256))=CAST(h.run_id AS BINARY(256))
              AND CAST(e.turn_id AS BINARY(256))=CAST(t.id AS BINARY(256))
            """ + ORIGINAL + """
              AND r.finished=TRUE AND r.status='COMPLETED' AND r.assistant_message_id=m.id AND a.assistant_message_id=m.id
              AND ((a.status='COMPLETED' AND t.status='COMPLETED' AND t.active_run_id IS NULL)
                OR (%s))
            """.formatted(ORIGINAL_RUNNING);

    void publish(long actor, String session, String run, long answer) {
        if (jdbc.update("""
                UPDATE ai_chat_business_draft SET assistant_message_id=?
                WHERE actor_id=? AND session_id=? AND run_id=? AND assistant_message_id IS NULL
                """, answer, actor, session, run) == 0) return;
        var ready = rows(SOURCE + ORIGINAL + """
                AND d.assistant_message_id=? AND r.finished=FALSE AND r.status='RUNNING'
                AND %s
                AND a.assistant_message_id IS NULL AND r.assistant_message_id IS NULL ORDER BY d.id
                """.formatted(ORIGINAL_RUNNING), actor, answer);
        for (var row : ready) {
            if (!session.equals(row.session()) || !run.equals(row.run())) continue;
            jdbc.update("""
                    INSERT INTO ai_chat_evidence_ref(session_id,run_id,turn_id,user_id,message_id,kind,card_json,answer_final)
                    VALUES(?,?,?,?,?,'FORM',?,TRUE)
                    """, session, run, row.turn(), actor, answer, DraftInputs.encode(java.util.Map.of("id", row.id())));
        }
    }

    Row byId(long actor, String id, boolean lock) {
        var rows = rows(PUBLISHED + " AND d.draft_id=?" + (lock ? " FOR UPDATE" : ""), actor, id);
        return rows.size() == 1 && rows.get(0).id().equals(id) ? rows.get(0) : null;
    }

    Row byEvidence(long actor, long evidenceId) {
        var rows = rows(PUBLISHED + " AND e.id=?", actor, evidenceId);
        return rows.size() == 1 ? rows.get(0) : null;
    }

    private List<Row> rows(String sql, long actor, Object key) {
        return jdbc.query(sql, (rs, n) -> {
            String question = rs.getString("content");
            if (question == null || !sha256(question).equals(rs.getString("message_digest"))) return null;
            return new Row(rs.getString("draft_id"), rs.getLong("version"), rs.getString("step_key"),
                    DraftInputs.decode(rs.getString("fields_json"), DraftFields.class),
                    DraftInputs.decode(rs.getString("targets_json"), DraftTargets.Snapshot.class),
                    rs.getBoolean("stale_targets"), rs.getObject("business_id", Long.class),
                    rs.getString("business_digest"), rs.getString("session_id"), rs.getString("turn_id"), rs.getString("run_id"));
        }, actor, key).stream().filter(java.util.Objects::nonNull).toList();
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
