package db.finalmigration;

import db.support.AiOpsInteractionSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_73__ai_ops_interaction extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return AiOpsInteractionSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        AiOpsInteractionSchema.install(context.getConnection());
    }
}
