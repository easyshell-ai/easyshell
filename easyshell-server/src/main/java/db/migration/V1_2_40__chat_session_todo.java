package db.migration;

import db.support.ChatSessionTodoSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_40__chat_session_todo extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatSessionTodoSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatSessionTodoSchema.install(context.getConnection());
    }
}
