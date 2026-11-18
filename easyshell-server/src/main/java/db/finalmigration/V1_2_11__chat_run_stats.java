package db.finalmigration;

import db.support.ChatRunStatsSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_11__chat_run_stats extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatRunStatsSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_chat_run_stats"))
            ChatRunStatsSchema.install(context.getConnection());
    }
}
