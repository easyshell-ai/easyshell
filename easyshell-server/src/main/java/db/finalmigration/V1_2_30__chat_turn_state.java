package db.finalmigration;

import db.support.ChatTurnSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Authoritative chat turn lifecycle. */
public class V1_2_30__chat_turn_state extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatTurnSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatTurnSchema.install(context.getConnection());
    }
}
