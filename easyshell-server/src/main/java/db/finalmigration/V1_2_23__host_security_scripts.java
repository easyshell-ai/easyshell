package db.finalmigration;

import db.support.HostSecurityScriptSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** H-2 fixed script versions and attempts. H-1 baseline resources remain checksum-frozen. */
public class V1_2_23__host_security_scripts extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return HostSecurityScriptSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        HostSecurityScriptSchema.install(context.getConnection());
    }
}
