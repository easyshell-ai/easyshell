package db.finalmigration;

import db.support.HostTagSuggestionSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_59__host_tag_suggestions extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return HostTagSuggestionSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        HostTagSuggestionSchema.install(context.getConnection());
    }
}
