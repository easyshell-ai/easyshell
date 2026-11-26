package db.finalmigration;

import db.support.MonitorSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Platform availability and bandwidth probes. */
public class V1_2_32__monitor_probe extends BaseJavaMigration {
    @Override public Integer getChecksum() { return MonitorSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        MonitorSchema.install(context.getConnection());
    }
}
