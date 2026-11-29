package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Shared by the historical and final Flyway chains. No existing table or audit is rewritten. */
public final class ChatContextBranchSchema {
    private ChatContextBranchSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_context_state (session_id VARCHAR(64) PRIMARY KEY, revision BIGINT NOT NULL, "
                    + "restore_revision BIGINT NULL, branch_source_session_id VARCHAR(64) NULL, "
                    + "branch_from_message_id BIGINT NULL, branch_boundary VARCHAR(8) NULL, "
                    + "CONSTRAINT ck_chat_context_revision CHECK (revision >= 0), "
                    + "CONSTRAINT ck_chat_context_boundary CHECK (branch_boundary IS NULL OR branch_boundary IN ('BEFORE','THROUGH')))",
            "CREATE TABLE ai_chat_context_revision (session_id VARCHAR(64) NOT NULL, revision BIGINT NOT NULL, "
                    + "operation VARCHAR(16) NOT NULL, created_by BIGINT NOT NULL, "
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), PRIMARY KEY(session_id, revision))",
            "CREATE TABLE ai_chat_context_entry (session_id VARCHAR(64) NOT NULL, revision BIGINT NOT NULL, "
                    + "ordinal BIGINT NOT NULL, source_session_id VARCHAR(64) NOT NULL, source_message_id BIGINT NOT NULL, "
                    + "PRIMARY KEY(session_id, revision, ordinal), "
                    + "CONSTRAINT uk_chat_context_message UNIQUE(session_id, revision, source_message_id), "
                    + "CONSTRAINT fk_chat_context_revision FOREIGN KEY(session_id, revision) "
                    + "REFERENCES ai_chat_context_revision(session_id, revision), "
                    + "CONSTRAINT fk_chat_context_source_message FOREIGN KEY(source_message_id) REFERENCES ai_chat_message(id))",
            "CREATE INDEX idx_chat_context_source ON ai_chat_context_entry(source_session_id, source_message_id)",
            "CREATE TABLE ai_chat_context_fork_key (actor_user_id BIGINT NOT NULL, key_digest VARCHAR(64) NOT NULL, "
                    + "request_digest VARCHAR(64) NOT NULL, result_session_id VARCHAR(64) NOT NULL, "
                    + "PRIMARY KEY(actor_user_id, key_digest))"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat context database");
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
