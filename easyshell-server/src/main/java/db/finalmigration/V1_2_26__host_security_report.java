package db.finalmigration;

import db.support.HostSecurityReportSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** H-4 immutable report snapshot/PDF metadata; H-1/H-2/H-3 resources remain checksum-frozen. */
public class V1_2_26__host_security_report extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return HostSecurityReportSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        HostSecurityReportSchema.install(context.getConnection());
    }
}
