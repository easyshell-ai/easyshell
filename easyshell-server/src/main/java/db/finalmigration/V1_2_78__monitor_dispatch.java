package db.finalmigration;

import db.support.MonitorDispatchSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_78__monitor_dispatch extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return MonitorDispatchSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        MonitorDispatchSchema.install(context.getConnection());
    }
}
