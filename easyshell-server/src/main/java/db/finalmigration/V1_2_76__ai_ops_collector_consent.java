package db.finalmigration;

import db.support.AiOpsCollectorConsentSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_76__ai_ops_collector_consent extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return AiOpsCollectorConsentSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        AiOpsCollectorConsentSchema.install(context.getConnection());
    }
}
