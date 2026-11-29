package db.migration;

import db.support.ChatNotificationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_35__chat_notification extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatNotificationSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatNotificationSchema.install(context.getConnection());
    }
}
