package db.finalmigration;

import db.support.ProviderRegistrySchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_13__provider_registry extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ProviderRegistrySchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_provider_connection"))
            ProviderRegistrySchema.install(context.getConnection());
    }
}
