package db.finalmigration;

import db.support.MonitorPassiveSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_79__monitor_passive extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return MonitorPassiveSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        MonitorPassiveSchema.install(context.getConnection());
    }
}
