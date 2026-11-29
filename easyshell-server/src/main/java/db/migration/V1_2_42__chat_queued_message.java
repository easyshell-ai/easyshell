package db.migration;

import db.support.ChatQueueSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_42__chat_queued_message extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatQueueSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatQueueSchema.install(context.getConnection());
    }
}
