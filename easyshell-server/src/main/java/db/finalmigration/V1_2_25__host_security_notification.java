package db.finalmigration;

import db.support.HostSecurityNotificationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** H-3B durable notification outbox; H-1/H-2/H-3A resources remain checksum-frozen. */
public class V1_2_25__host_security_notification extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return HostSecurityNotificationSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        HostSecurityNotificationSchema.install(context.getConnection());
    }
}
