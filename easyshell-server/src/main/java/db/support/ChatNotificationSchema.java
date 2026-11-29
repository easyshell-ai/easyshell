package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Durable per-user notification facts; summaries never contain raw commands or secrets. */
public final class ChatNotificationSchema {
    private ChatNotificationSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_notification ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "user_id BIGINT NOT NULL,"
                    + "session_id VARCHAR(64) NULL,"
                    + "group_session_id VARCHAR(64) NULL,"
                    + "run_id VARCHAR(64) NULL,"
                    + "request_id VARCHAR(64) NULL,"
                    + "kind VARCHAR(32) NOT NULL,"
                    + "title VARCHAR(200) NOT NULL,"
                    + "body VARCHAR(500) NULL,"
                    + "state VARCHAR(16) NOT NULL DEFAULT 'UNREAD',"
                    + "dedupe_key VARCHAR(191) NOT NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "read_at TIMESTAMP(6) NULL,"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT uk_chat_notification_dedupe UNIQUE(user_id, dedupe_key),"
                    + "CONSTRAINT ck_chat_notification_state CHECK (state IN ('UNREAD','READ')))",
            "CREATE INDEX idx_chat_notification_user ON ai_chat_notification(user_id, state, created_at)",
            "CREATE INDEX idx_chat_notification_session ON ai_chat_notification(session_id, user_id)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat notification database");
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
