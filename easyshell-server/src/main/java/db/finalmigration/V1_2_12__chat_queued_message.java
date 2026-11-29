package db.finalmigration;

import db.support.ChatQueueSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_12__chat_queued_message extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatQueueSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_chat_queued_message"))
            ChatQueueSchema.install(context.getConnection());
    }
}
