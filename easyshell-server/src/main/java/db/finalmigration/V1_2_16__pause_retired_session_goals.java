package db.finalmigration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_16__pause_retired_session_goals extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.executeUpdate("UPDATE ai_session_goal SET state='PAUSED', auto_continue=FALSE, "
                    + "reason='功能已下线', version=version+1, updated_at=CURRENT_TIMESTAMP(6) "
                    + "WHERE state='ACTIVE'");
        }
    }
}
