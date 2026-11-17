package db.finalmigration;

import db.support.ChatSourceContextSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_9__chat_source_context extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatSourceContextSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_chat_source_context"))
            ChatSourceContextSchema.install(context.getConnection());
    }
}
