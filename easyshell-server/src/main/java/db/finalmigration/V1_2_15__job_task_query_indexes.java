package db.finalmigration;

import db.support.JdbcSchemaSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.Statement;

public class V1_2_15__job_task_query_indexes extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        createIndex(connection, "job", "idx_job_status_started", "status, started_at");
        createIndex(connection, "job", "idx_job_agent_status", "agent_id, status");
        createIndex(connection, "job", "idx_job_agent_created", "agent_id, created_at");
        createIndex(connection, "task", "idx_task_created", "created_at, id");
        createIndex(connection, "task", "idx_task_status_created", "status, created_at");
        createIndex(connection, "agent", "idx_agent_status", "status");
    }

    private static void createIndex(Connection connection, String table, String index, String columns) throws Exception {
        if (JdbcSchemaSupport.indexExists(connection, table, index)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE INDEX " + index + " ON " + table + "(" + columns + ")");
        }
    }
}
