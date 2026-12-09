package db.finalmigration;

import db.support.ClusterRuleCustomSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_60__cluster_rule_custom extends BaseJavaMigration {
    @Override
    public Integer getChecksum() { return ClusterRuleCustomSchema.checksum(); }

    @Override
    public void migrate(Context context) throws Exception {
        ClusterRuleCustomSchema.install(context.getConnection());
    }
}
