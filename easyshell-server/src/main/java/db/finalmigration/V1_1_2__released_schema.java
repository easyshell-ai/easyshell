package db.finalmigration;

import db.support.FinalSchemaInstaller;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Only discovered with explicit classpath:db/finalmigration location. */
public class V1_1_2__released_schema extends BaseJavaMigration {
    @Override public Integer getChecksum() { return FinalSchemaInstaller.resourceChecksum(true); }
    @Override public void migrate(Context context) throws Exception {
        FinalSchemaInstaller.installReleasedBaseline(context.getConnection());
    }
}
