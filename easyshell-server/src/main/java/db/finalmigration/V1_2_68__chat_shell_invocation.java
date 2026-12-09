package db.finalmigration;

import db.support.ChatShellInvocationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_68__chat_shell_invocation extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return ChatShellInvocationSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        ChatShellInvocationSchema.install(context.getConnection());
    }
}
