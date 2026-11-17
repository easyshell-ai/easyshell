package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Personal work state and read watermark per user/session; execution status remains in run snapshots. */
public final class ChatWorkStateSchema {
    private ChatWorkStateSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_work_state ("
                    + "user_id BIGINT NOT NULL,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "started_at TIMESTAMP(6) NULL,"
                    + "done_at TIMESTAMP(6) NULL,"
                    + "viewed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(user_id, session_id),"
                    + "CONSTRAINT ck_chat_work_state CHECK (state IN ('IDLE','IN_WORK','DONE')))",
            "CREATE INDEX idx_chat_work_user_state ON ai_chat_work_state(user_id, state, updated_at)",
            "CREATE INDEX idx_chat_work_session ON ai_chat_work_state(session_id, user_id)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat work state database");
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
