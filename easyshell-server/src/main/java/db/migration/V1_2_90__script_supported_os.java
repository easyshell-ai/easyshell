package db.migration;

import db.support.ScriptSupportedOSSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_90__script_supported_os extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return ScriptSupportedOSSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        ScriptSupportedOSSchema.install(context.getConnection());
    }
}
