package db.previewmigration;

import db.support.HostProvisionFinalizeSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Persist uninstall platform-finalization separately from the remote attempt result. */
public class V1_2_45__host_provision_finalize_state extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostProvisionFinalizeSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        HostProvisionFinalizeSchema.install(context.getConnection());
    }
}
