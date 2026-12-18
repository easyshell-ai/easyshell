package db.finalmigration;

import db.support.ScheduledScriptSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_80__scheduled_script extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return ScheduledScriptSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        ScheduledScriptSchema.install(context.getConnection());
    }
}
