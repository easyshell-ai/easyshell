package db.finalmigration;

import db.support.SubagentNotificationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Durable sub-agent terminal notification outbox for parent inbox delivery. */
public class V1_2_27__subagent_terminal_notification extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return SubagentNotificationSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        SubagentNotificationSchema.install(context.getConnection());
    }
}
