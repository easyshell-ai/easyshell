package db.finalmigration;

import db.support.AiOpsRelatedFaultsSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_74__ai_ops_related_faults extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return AiOpsRelatedFaultsSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        AiOpsRelatedFaultsSchema.install(context.getConnection());
    }
}
