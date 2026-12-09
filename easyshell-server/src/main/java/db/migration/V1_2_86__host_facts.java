package db.migration;

import db.support.HostFactsSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_86__host_facts extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostFactsSchema.checksum(); }

    @Override public void migrate(Context context) throws Exception {
        HostFactsSchema.install(context.getConnection());
    }
}
