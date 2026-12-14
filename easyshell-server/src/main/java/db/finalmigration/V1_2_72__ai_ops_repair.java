package db.finalmigration;

import db.support.AiOpsRepairSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_72__ai_ops_repair extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return AiOpsRepairSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        AiOpsRepairSchema.install(context.getConnection());
    }
}
