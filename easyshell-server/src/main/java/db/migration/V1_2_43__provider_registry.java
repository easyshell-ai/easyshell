package db.migration;

import db.support.ProviderRegistrySchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_43__provider_registry extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ProviderRegistrySchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ProviderRegistrySchema.install(context.getConnection());
    }
}
