package db.finalmigration;

import db.support.JdbcSchemaSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** H-2 result payload columns; the frozen V1_2_0 baseline resources stay unchanged. */
public class V1_2_22__job_result_payload extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!JdbcSchemaSupport.columnExists(connection, "job", "result_payload")) {
            try (var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE job ADD COLUMN result_payload MEDIUMTEXT NULL");
            }
        }
        if (!JdbcSchemaSupport.columnExists(connection, "job_send_attempt", "result_payload")) {
            try (var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE job_send_attempt ADD COLUMN result_payload MEDIUMTEXT NULL");
            }
        }
    }
}
