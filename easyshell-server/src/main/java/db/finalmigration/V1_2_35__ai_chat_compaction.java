package db.finalmigration;

import db.support.ChatCompactionSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Summary checkpoint table for model-context compaction. */
public class V1_2_35__ai_chat_compaction extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ChatCompactionSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ChatCompactionSchema.install(context.getConnection());
    }
}
