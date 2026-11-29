package db.finalmigration;

import db.support.ChatContextBranchSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_1__chat_context_branches extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatContextBranchSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatContextBranchSchema.install(context.getConnection());
    }
}
