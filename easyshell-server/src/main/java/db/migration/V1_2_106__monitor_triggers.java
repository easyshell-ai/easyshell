package db.migration;

import db.support.MonitorTriggerSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_106__monitor_triggers extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return MonitorTriggerSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        MonitorTriggerSchema.install(context.getConnection());
    }
}
