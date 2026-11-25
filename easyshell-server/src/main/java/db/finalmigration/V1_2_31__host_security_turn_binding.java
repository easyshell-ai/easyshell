package db.finalmigration;

import db.support.HostSecurityTurnBindingSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Bind scans to the authoritative chat turn. */
public class V1_2_31__host_security_turn_binding extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostSecurityTurnBindingSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        HostSecurityTurnBindingSchema.install(context.getConnection());
    }
}
