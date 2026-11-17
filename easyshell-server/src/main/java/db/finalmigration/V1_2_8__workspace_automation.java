package db.finalmigration;

import db.support.WorkspaceAutomationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_8__workspace_automation extends BaseJavaMigration {
    @Override public Integer getChecksum() { return WorkspaceAutomationSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        for (String table : new String[]{"ai_session_goal", "ai_chat_review", "ai_multirun_group", "ai_multirun_lane"}) {
            if (!db.support.JdbcSchemaSupport.tableExists(connection, table)) {
                try (var statement = connection.createStatement()) {
                    for (String sql : WorkspaceAutomationSchema.DDL) {
                        String target = sql.toLowerCase(java.util.Locale.ROOT);
                        if (target.contains(table)) statement.execute(sql);
                    }
                }
            }
        }
    }
}
