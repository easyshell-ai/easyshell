package db.finalmigration;

import db.support.ClusterCustomFieldSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Cluster custom field definitions and membership values for the final schema chain. */
public class V1_2_39__cluster_custom_fields extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ClusterCustomFieldSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ClusterCustomFieldSchema.install(context.getConnection());
    }
}
