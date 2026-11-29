package db.migration;

import db.support.ScheduleOccurrenceSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_2_37__schedule_occurrence extends BaseJavaMigration {
    @Override public Integer getChecksum() { return ScheduleOccurrenceSchema.checksum(); }
    @Override public void migrate(Context context) throws Exception {
        ScheduleOccurrenceSchema.install(context.getConnection());
    }
}
