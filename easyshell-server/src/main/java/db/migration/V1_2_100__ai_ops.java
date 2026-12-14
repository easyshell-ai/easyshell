package db.migration;

import db.support.AiOpsSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_100__ai_ops extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return AiOpsSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        AiOpsSchema.install(context.getConnection());
    }
}
