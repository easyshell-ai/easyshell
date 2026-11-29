package db.finalmigration;

import db.support.ScheduleOccurrenceSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_7__schedule_occurrence extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ScheduleOccurrenceSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!db.support.JdbcSchemaSupport.columnExists(connection, "ai_scheduled_task", "time_zone")) {
            try (var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE ai_scheduled_task ADD COLUMN time_zone VARCHAR(64) NULL");
            }
        }
        if (!db.support.JdbcSchemaSupport.tableExists(connection, "ai_schedule_occurrence")) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE ai_schedule_occurrence ("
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
                        + "CONSTRAINT ck_schedule_occurrence_state CHECK (state IN ('CLAIMED','SENT','COMPLETED','FAILED','UNKNOWN')))");
                statement.execute("CREATE INDEX idx_schedule_occurrence_task ON ai_schedule_occurrence(scheduled_task_id, created_at)");
            }
        }
    }
}
