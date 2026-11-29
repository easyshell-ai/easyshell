package db.finalmigration;

import db.support.HostSecurityScheduleSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** H-3 typed scheduled security scans; H-1/H-2 resources remain checksum-frozen. */
public class V1_2_24__host_security_schedule extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return HostSecurityScheduleSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        HostSecurityScheduleSchema.install(context.getConnection());
    }
}
