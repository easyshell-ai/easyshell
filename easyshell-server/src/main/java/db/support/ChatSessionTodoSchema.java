package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Session-scoped working checklist written by the agent, separate from project todos. */
public final class ChatSessionTodoSchema {
    private ChatSessionTodoSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_session_todo ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "user_id BIGINT NOT NULL,"
                    + "todo_text VARCHAR(1000) NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "position_index INT NOT NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT ck_session_todo_state CHECK (state IN ('PENDING','IN_PROGRESS','COMPLETED','CANCELLED')))",
            "CREATE INDEX idx_session_todo_session ON ai_chat_session_todo(session_id, position_index)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported session todo database");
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
