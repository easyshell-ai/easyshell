package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Shared by the historical and final Flyway chains. Additive table only. */
public final class ChatQuestionSchema {
    private ChatQuestionSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_question ("
                    + "id VARCHAR(64) NOT NULL PRIMARY KEY,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "run_id VARCHAR(64) NULL,"
                    + "request_type VARCHAR(16) NOT NULL,"
                    + "question_text VARCHAR(2000) NOT NULL,"
                    + "schema_json MEDIUMTEXT NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "request_version BIGINT NOT NULL DEFAULT 1,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "expires_at TIMESTAMP(6) NOT NULL,"
                    + "resolved_at TIMESTAMP(6) NULL,"
                    + "resolved_by BIGINT NULL,"
                    + "answer_json MEDIUMTEXT NULL,"
                    + "CONSTRAINT ck_ai_chat_question_state CHECK (state IN ('PENDING','ANSWERED','REJECTED','SKIPPED','EXPIRED','CANCELLED')),"
                    + "CONSTRAINT ck_ai_chat_question_version CHECK (request_version >= 1))",
            "CREATE INDEX idx_ai_chat_question_session ON ai_chat_question(session_id, state, created_at)",
            "CREATE INDEX idx_ai_chat_question_expiry ON ai_chat_question(state, expires_at)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat question database");
        }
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
