package db.finalmigration;

import db.support.ChatWorkMessageWatermarkSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_4__chat_work_message_watermark extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatWorkMessageWatermarkSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatWorkMessageWatermarkSchema.install(context.getConnection());
    }
}
