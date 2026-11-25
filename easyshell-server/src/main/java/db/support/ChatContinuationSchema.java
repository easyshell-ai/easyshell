package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Durable suspension record for AI-34 stage 2. Additive table only. */
public final class ChatContinuationSchema {
    private ChatContinuationSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_continuation ("
                    + "id VARCHAR(64) NOT NULL PRIMARY KEY,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "user_id BIGINT NOT NULL,"
                    + "suspended_run_id VARCHAR(64) NOT NULL,"
                    + "loop_kind VARCHAR(16) NOT NULL,"
                    + "wait_kind VARCHAR(24) NOT NULL,"
                    + "wait_ref VARCHAR(64) NOT NULL,"
                    + "pending_tool_call_id VARCHAR(128) NOT NULL,"
                    + "pending_tool_name VARCHAR(128) NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "version BIGINT NOT NULL DEFAULT 1,"
                    + "payload_version INT NOT NULL DEFAULT 1,"
                    + "payload_json LONGTEXT NULL,"
                    + "context_fingerprint VARCHAR(64) NOT NULL,"
                    + "authorization_digest CHAR(64) NULL,"
                    + "runtime_digest CHAR(64) NULL,"
                    + "answer_json LONGTEXT NULL,"
                    + "parent_continuation_id VARCHAR(64) NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "expires_at TIMESTAMP(6) NOT NULL,"
                    + "resolved_at TIMESTAMP(6) NULL,"
                    + "CONSTRAINT uk_chat_continuation_wait_ref UNIQUE (wait_ref),"
                    + "CONSTRAINT ck_chat_continuation_loop CHECK (loop_kind IN ('MAIN','SUBAGENT','PLANNER','PLAN_CONFIRM')),"
                    + "CONSTRAINT ck_chat_continuation_wait CHECK (wait_kind IN ('QUESTION','RISK_CONFIRMATION','REPEATED_CALL','PLAN_CONFIRMATION')),"
                    + "CONSTRAINT ck_chat_continuation_state CHECK (state IN ('WAITING','READY','RESUMING','RESUMED','CANCELLED','EXPIRED','INTERRUPTED','STALE')),"
                    + "CONSTRAINT ck_chat_continuation_version CHECK (version >= 1))",
            "CREATE INDEX idx_chat_continuation_session ON ai_chat_continuation(session_id, state)",
            "CREATE INDEX idx_chat_continuation_expiry ON ai_chat_continuation(state, expires_at)"
    );

    public static void install(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            for (String sql : DDL) statement.execute(sql);
        }
    }

    public static int checksum() {
        var crc = new java.util.zip.CRC32();
        crc.update(String.join("\n", DDL).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
