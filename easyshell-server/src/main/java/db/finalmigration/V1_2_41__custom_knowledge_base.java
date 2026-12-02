package db.finalmigration;

import db.support.CustomKnowledgeSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Owner-scoped custom knowledge bases and read-only system guide. */
public class V1_2_41__custom_knowledge_base extends BaseJavaMigration {
    @Override public Integer getChecksum() { return CustomKnowledgeSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        CustomKnowledgeSchema.install(context.getConnection());
    }
}
