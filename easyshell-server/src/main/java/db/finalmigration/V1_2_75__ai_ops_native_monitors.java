package db.finalmigration;

import db.support.AiOpsNativeMonitorSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_75__ai_ops_native_monitors extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return AiOpsNativeMonitorSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        AiOpsNativeMonitorSchema.install(context.getConnection());
    }
}
