package db.finalmigration;

import db.support.ChatNotificationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_5__chat_notification extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatNotificationSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_chat_notification"))
            ChatNotificationSchema.install(context.getConnection());
    }
}
