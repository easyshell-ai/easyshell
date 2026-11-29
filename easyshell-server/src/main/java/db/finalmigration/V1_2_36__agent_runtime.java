package db.finalmigration;

import db.support.AgentRuntimeSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Agent runtime metadata columns for the final schema chain. */
public class V1_2_36__agent_runtime extends BaseJavaMigration {
    @Override public Integer getChecksum() { return AgentRuntimeSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        AgentRuntimeSchema.install(context.getConnection());
    }
}
