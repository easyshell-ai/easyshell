package db.finalmigration;

import db.support.HostFactsCapacitySchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_65__classification_capacity_facts extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostFactsCapacitySchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        HostFactsCapacitySchema.install(context.getConnection());
    }
}
