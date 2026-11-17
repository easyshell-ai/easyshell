package db.finalmigration;

import db.support.ProjectKnowledgeSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_6__project_knowledge extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ProjectKnowledgeSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        if (!db.support.JdbcSchemaSupport.tableExists(context.getConnection(), "ai_project_knowledge"))
            ProjectKnowledgeSchema.install(context.getConnection());
    }
}
