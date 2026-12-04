package db.migration;

import db.support.WorkspaceSharedExtensionsSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.SQLException;

public class V1_2_85__workspace_shared_extensions extends BaseJavaMigration {
    @Override public Integer getChecksum() { return WorkspaceSharedExtensionsSchema.checksum(); }

    @Override public void migrate(Context context) throws SQLException {
        WorkspaceSharedExtensionsSchema.install(context.getConnection());
    }
}
