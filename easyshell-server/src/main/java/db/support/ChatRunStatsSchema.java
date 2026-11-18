package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** One row per chat run; token/cache/cost fields stay null when the provider does not report them. */
public final class ChatRunStatsSchema {
    private ChatRunStatsSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_chat_run_stats ("
                    + "run_id VARCHAR(64) NOT NULL,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "status VARCHAR(32) NOT NULL,"
                    + "started_at TIMESTAMP(6) NOT NULL,"
                    + "finished_at TIMESTAMP(6) NULL,"
                    + "elapsed_ms BIGINT NULL,"
                    + "first_token_ms BIGINT NULL,"
                    + "model_time_ms BIGINT NULL,"
                    + "tool_time_ms BIGINT NULL,"
                    + "steps INT NOT NULL DEFAULT 0,"
                    + "input_tokens BIGINT NULL,"
                    + "output_tokens BIGINT NULL,"
                    + "cached_tokens BIGINT NULL,"
                    + "cost_microusd BIGINT NULL,"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(run_id))",
            "CREATE INDEX idx_chat_run_stats_session ON ai_chat_run_stats(session_id, started_at)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat run stats database");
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
