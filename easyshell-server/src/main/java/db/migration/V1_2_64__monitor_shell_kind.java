package db.migration;

import db.support.MonitorShellKindSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Dialect-specific repair of the monitor kind check for SHELL. */
public class V1_2_64__monitor_shell_kind extends BaseJavaMigration {
    @Override public Integer getChecksum() { return MonitorShellKindSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        MonitorShellKindSchema.install(context.getConnection());
    }
}
