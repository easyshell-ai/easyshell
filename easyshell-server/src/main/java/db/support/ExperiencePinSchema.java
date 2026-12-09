package db.support;

import java.sql.Connection;
import java.sql.SQLException;

public final class ExperiencePinSchema {
    private static final String TABLE = "ai_session_summary";
    private static final String PINNED = "ALTER TABLE ai_session_summary ADD COLUMN pinned_at TIMESTAMP(6) NULL";
    private static final String ORIGIN = "ALTER TABLE ai_session_summary ADD COLUMN origin_session_id VARCHAR(64) NULL";
    private static final String INDEX = "CREATE INDEX idx_session_summary_pin ON ai_session_summary(user_id,pinned_at,id)";

    private ExperiencePinSchema() {}

    public static int checksum() {
        return (PINNED + ORIGIN + INDEX).hashCode();
    }

    public static void install(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            if (!JdbcSchemaSupport.columnExists(connection, TABLE, "pinned_at")) statement.execute(PINNED);
            if (!JdbcSchemaSupport.columnExists(connection, TABLE, "origin_session_id")) statement.execute(ORIGIN);
            if (!JdbcSchemaSupport.indexExists(connection, TABLE, "idx_session_summary_pin")) statement.execute(INDEX);
        }
    }
}
