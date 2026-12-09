package db.finalmigration;

import db.support.ExperiencePinSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_64__experience_pins extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ExperiencePinSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ExperiencePinSchema.install(context.getConnection());
    }
}
