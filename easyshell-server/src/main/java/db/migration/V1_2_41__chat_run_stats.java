package db.migration;

import db.support.ChatRunStatsSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_41__chat_run_stats extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatRunStatsSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatRunStatsSchema.install(context.getConnection());
    }
}
