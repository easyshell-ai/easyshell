package db.finalmigration;

import db.support.HostSshKeySchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Per-host SSH host key pin for trust-on-first-use. */
public class V1_2_40__host_ssh_key extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostSshKeySchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        HostSshKeySchema.install(context.getConnection());
    }
}
