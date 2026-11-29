package db.finalmigration;

import db.support.HostSecurityUsabilitySchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Host security usability columns (scan ai_run_id and finding severity_rationale). */
public class V1_2_28__host_security_usability extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return HostSecurityUsabilitySchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        HostSecurityUsabilitySchema.install(context.getConnection());
    }
}
