package db.finalmigration;

import db.support.ChatSessionTodoSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_10__chat_session_todo extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatSessionTodoSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_chat_session_todo"))
            ChatSessionTodoSchema.install(context.getConnection());
    }
}
