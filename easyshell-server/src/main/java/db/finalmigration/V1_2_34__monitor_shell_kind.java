package db.finalmigration;

import db.support.MonitorShellKindSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Repair the monitor kind check for SHELL. */
public class V1_2_34__monitor_shell_kind extends BaseJavaMigration {
    @Override public Integer getChecksum() { return MonitorShellKindSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        MonitorShellKindSchema.install(context.getConnection());
    }
}
