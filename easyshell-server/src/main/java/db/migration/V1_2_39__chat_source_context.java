package db.migration;

import db.support.ChatSourceContextSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_39__chat_source_context extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatSourceContextSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatSourceContextSchema.install(context.getConnection());
    }
}
