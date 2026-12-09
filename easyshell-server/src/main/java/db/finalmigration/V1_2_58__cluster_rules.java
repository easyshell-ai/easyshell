package db.finalmigration;

import db.support.ClusterRuleSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_58__cluster_rules extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return ClusterRuleSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        ClusterRuleSchema.install(context.getConnection());
    }
}
