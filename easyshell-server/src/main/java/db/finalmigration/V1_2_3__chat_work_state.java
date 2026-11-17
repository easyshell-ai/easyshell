package db.finalmigration;

import db.support.ChatWorkStateSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_3__chat_work_state extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatWorkStateSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_chat_work_state"))
            ChatWorkStateSchema.install(context.getConnection());
    }
}
