package db.finalmigration;

import db.support.MonitorObservationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_70__monitor_observations extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return MonitorObservationSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        MonitorObservationSchema.install(context.getConnection());
    }
}
