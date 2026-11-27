package db.finalmigration;

import db.support.AgentLifecycleSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Agent bootstrap sessions, per-host config overrides and credential session linkage. */
public class V1_2_37__agent_lifecycle extends BaseJavaMigration {
    @Override public Integer getChecksum() { return AgentLifecycleSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        AgentLifecycleSchema.install(context.getConnection());
    }
}
