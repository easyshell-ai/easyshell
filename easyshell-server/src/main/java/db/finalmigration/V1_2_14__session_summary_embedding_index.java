package db.finalmigration;

import db.support.JdbcSchemaSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_14__session_summary_embedding_index extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!JdbcSchemaSupport.indexExists(connection, "ai_session_summary", "idx_session_summary_embedding")) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE INDEX idx_session_summary_embedding ON ai_session_summary(embedding_id)");
            }
        }
    }
}
