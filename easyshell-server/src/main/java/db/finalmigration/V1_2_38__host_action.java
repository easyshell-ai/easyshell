package db.finalmigration;

import db.support.HostActionSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** At-most-once host lifecycle action ledger for the final schema chain. */
public class V1_2_38__host_action extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostActionSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        HostActionSchema.install(context.getConnection());
    }
}
