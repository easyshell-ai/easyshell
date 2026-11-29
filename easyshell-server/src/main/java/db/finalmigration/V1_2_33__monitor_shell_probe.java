package db.finalmigration;

import db.support.MonitorShellSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Shell probe columns, alert policy and the extended kind constraint. */
public class V1_2_33__monitor_shell_probe extends BaseJavaMigration {
    @Override public Integer getChecksum() { return MonitorShellSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        MonitorShellSchema.install(context.getConnection());
    }
}
