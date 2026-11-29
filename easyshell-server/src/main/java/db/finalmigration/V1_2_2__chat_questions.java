package db.finalmigration;

import db.support.ChatQuestionSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_2__chat_questions extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatQuestionSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_chat_question"))
            ChatQuestionSchema.install(context.getConnection());
    }
}
