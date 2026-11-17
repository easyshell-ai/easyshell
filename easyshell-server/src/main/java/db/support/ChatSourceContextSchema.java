package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** User-supplied external source context; never fetched by the server, so no SSRF surface. */
public final class ChatSourceContextSchema {
    private ChatSourceContextSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_source_context ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "user_id BIGINT NOT NULL,"
                    + "kind VARCHAR(24) NOT NULL,"
                    + "title VARCHAR(200) NOT NULL,"
                    + "reference VARCHAR(1000) NULL,"
                    + "content TEXT NULL,"
                    + "content_digest VARCHAR(64) NOT NULL,"
                    + "version BIGINT NOT NULL DEFAULT 1,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT ck_source_context_kind CHECK (kind IN ('ISSUE','ALERT','DASHBOARD','TASK_LOG','URL','NOTE')))",
            "CREATE INDEX idx_source_context_session ON ai_chat_source_context(session_id, created_at)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported source context database");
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
