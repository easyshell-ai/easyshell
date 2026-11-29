package db.migration;

import db.support.WorkspaceAutomationSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_38__workspace_automation extends BaseJavaMigration {
    @Override public Integer getChecksum() { return WorkspaceAutomationSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        WorkspaceAutomationSchema.install(context.getConnection());
    }
}
