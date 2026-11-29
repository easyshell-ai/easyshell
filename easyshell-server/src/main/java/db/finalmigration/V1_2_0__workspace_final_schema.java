package db.finalmigration;

import db.support.FinalSchemaInstaller;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Candidate chain; current production migration location is deliberately unchanged. */
public class V1_2_0__workspace_final_schema extends BaseJavaMigration {
    @Override public Integer getChecksum() { return FinalSchemaInstaller.resourceChecksum(false); }
    @Override public void migrate(Context context) throws Exception {
        FinalSchemaInstaller.installFinal(context.getConnection());
    }
}
