package db.previewmigration;

import db.support.HostLifecycleRegistrationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Persist deleting state and post-registration verification evidence. */
public class V1_2_46__host_lifecycle_registration_verified extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostLifecycleRegistrationSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        HostLifecycleRegistrationSchema.install(context.getConnection());
    }
}
