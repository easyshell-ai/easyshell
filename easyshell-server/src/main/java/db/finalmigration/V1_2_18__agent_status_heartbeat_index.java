package db.finalmigration;

import db.support.JdbcSchemaSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_18__agent_status_heartbeat_index extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!JdbcSchemaSupport.indexExists(connection, "agent", "idx_agent_status_heartbeat")) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE INDEX idx_agent_status_heartbeat ON agent(status, last_heartbeat)");
            }
        }
    }
}
