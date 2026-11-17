package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Schedule occurrence claim and sent/terminal facts, separate from report or run status. */
public final class ScheduleOccurrenceSchema {
    private ScheduleOccurrenceSchema() { }

    public static final List<String> DDL = List.of(
            "ALTER TABLE ai_scheduled_task ADD COLUMN time_zone VARCHAR(64) NULL",
            "CREATE TABLE ai_schedule_occurrence ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "scheduled_task_id BIGINT NOT NULL,"
                    + "slot_key VARCHAR(96) NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "report_id BIGINT NULL,"
                    + "task_id VARCHAR(64) NULL,"
                    + "error VARCHAR(500) NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT uk_schedule_occurrence_slot UNIQUE(scheduled_task_id, slot_key),"
                    + "CONSTRAINT ck_schedule_occurrence_state CHECK (state IN ('CLAIMED','SENT','COMPLETED','FAILED','UNKNOWN')))",
            "CREATE INDEX idx_schedule_occurrence_task ON ai_schedule_occurrence(scheduled_task_id, created_at)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported schedule occurrence database");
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
