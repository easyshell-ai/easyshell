package db.finalmigration;

import db.support.ChatQueueDeliverySchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_20__chat_queue_delivery extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatQueueDeliverySchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatQueueDeliverySchema.install(context.getConnection());
    }
}
