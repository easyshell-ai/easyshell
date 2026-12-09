package db.finalmigration;

import db.support.HostInventorySchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_66__host_inventory extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return HostInventorySchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        HostInventorySchema.install(context.getConnection());
    }
}
