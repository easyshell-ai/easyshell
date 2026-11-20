package db.finalmigration;

import db.support.ChatContinuationSchema;
import db.support.JdbcSchemaSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_19__chat_continuation extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatContinuationSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!JdbcSchemaSupport.tableExists(context.getConnection(), "ai_chat_continuation")) {
            ChatContinuationSchema.install(context.getConnection());
        }
    }
}
