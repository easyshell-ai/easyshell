package db.finalmigration;

import db.support.JdbcSchemaSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_17__registration_detection_parsed_index extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!JdbcSchemaSupport.indexExists(connection, "host_registration_detection", "idx_registration_detection_parsed")) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE INDEX idx_registration_detection_parsed ON host_registration_detection(parsed_at)");
            }
        }
    }
}
