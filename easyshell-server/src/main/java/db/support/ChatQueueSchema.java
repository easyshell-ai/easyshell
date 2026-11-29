package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Durable per-user chat follow-up queue. Source of truth across refreshes and devices. */
public final class ChatQueueSchema {
    private ChatQueueSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_queued_message ("
                    + "id BIGINT NOT NULL AUTO_INCREMENT,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "user_id BIGINT NOT NULL,"
                    + "source_ip VARCHAR(64) NULL,"
                    + "request_json LONGTEXT NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "attempts INT NOT NULL DEFAULT 0,"
                    + "next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "last_error VARCHAR(500) NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT ck_chat_queue_state CHECK (state IN ('PENDING','SENDING','FAILED')))",
            "CREATE INDEX idx_chat_queue_session ON ai_chat_queued_message(session_id,state,id)",
            "CREATE INDEX idx_chat_queue_due ON ai_chat_queued_message(state,next_attempt_at,id)",
            "CREATE INDEX idx_chat_queue_user ON ai_chat_queued_message(user_id,session_id,id)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat queue database");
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
