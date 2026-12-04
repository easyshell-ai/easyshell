package db.previewmigration;

import db.support.HostLifecycleProofSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_50__host_lifecycle_proof extends BaseJavaMigration {
    @Override public Integer getChecksum() { return HostLifecycleProofSchema.checksum(); }

    @Override public void migrate(Context context) throws java.sql.SQLException {
        HostLifecycleProofSchema.install(context.getConnection());
    }
}
