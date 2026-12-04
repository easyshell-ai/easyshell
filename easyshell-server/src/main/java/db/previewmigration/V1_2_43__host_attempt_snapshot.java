package db.previewmigration;

import db.support.HostProvisionAttemptSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Snapshot the bound bootstrap session and takeover provenance on each attempt. */
public class V1_2_43__host_attempt_snapshot extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostProvisionAttemptSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        HostProvisionAttemptSchema.install(context.getConnection());
    }
}
