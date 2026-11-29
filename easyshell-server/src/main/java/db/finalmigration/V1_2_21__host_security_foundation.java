package db.finalmigration;

import db.support.HostSecuritySchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** H-1 security domain tables. Independent of the checksum-frozen V1_2_0 baseline resources. */
public class V1_2_21__host_security_foundation extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return HostSecuritySchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        HostSecuritySchema.install(context.getConnection());
    }
}
