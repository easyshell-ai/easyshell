package db.previewmigration;

import db.support.JdbcSchemaSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_47__agent_observed_time extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        try (var statement = connection.createStatement()) {
            if (!JdbcSchemaSupport.columnExists(connection, "agent", "last_heartbeat_epoch_ms")) {
                statement.execute("ALTER TABLE agent ADD COLUMN last_heartbeat_epoch_ms BIGINT NULL");
            }
            if (!JdbcSchemaSupport.columnExists(connection, "agent", "registered_epoch_ms")) {
                statement.execute("ALTER TABLE agent ADD COLUMN registered_epoch_ms BIGINT NULL");
            }
            if (!JdbcSchemaSupport.indexExists(connection, "agent", "idx_agent_status_heartbeat_epoch")) {
                statement.execute("CREATE INDEX idx_agent_status_heartbeat_epoch ON agent(status, last_heartbeat_epoch_ms)");
            }
        }
    }
}
