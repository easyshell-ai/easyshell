package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** The incident owns the slot even if either transcript is subsequently removed. */
public abstract class IncidentFollowUpMigration extends BaseJavaMigration {
    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS ai_ops_follow_up (
                incident_id BIGINT PRIMARY KEY,
                attempt_id BIGINT NOT NULL,
                sample_run_id BIGINT NOT NULL,
                sample_json TEXT NOT NULL,
                session_id VARCHAR(64),
                run_id VARCHAR(64) UNIQUE,
                state VARCHAR(16) NOT NULL,
                due_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                INDEX idx_ops_follow_up_due (state,due_at,incident_id),
                INDEX idx_ops_follow_up_session (session_id)
            )
            """;

    @Override public Integer getChecksum() {
        var crc = new CRC32();
        crc.update(DDL.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override public void migrate(Context context) throws SQLException {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute(DDL);
        }
    }
}
