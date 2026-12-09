package db.migration;

import db.support.HostBatchSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_91__host_batch_operations extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return HostBatchSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        HostBatchSchema.install(context.getConnection());
    }
}
