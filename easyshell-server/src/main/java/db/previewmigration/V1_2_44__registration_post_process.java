package db.previewmigration;

import db.support.RegistrationPostProcessSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Durable post-authentication work queue; never blocks the Agent auth response. */
public class V1_2_44__registration_post_process extends BaseJavaMigration {
    @Override public Integer getChecksum() { return RegistrationPostProcessSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        RegistrationPostProcessSchema.install(context.getConnection());
    }
}
