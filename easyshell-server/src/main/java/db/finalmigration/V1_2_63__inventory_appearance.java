package db.finalmigration;

import db.support.InventoryAppearanceSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_63__inventory_appearance extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return InventoryAppearanceSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        InventoryAppearanceSchema.install(context.getConnection());
    }
}
