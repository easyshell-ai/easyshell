package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/** Preserve legacy behavior during the backfill, then switch the default for new definitions. */
public abstract class ScheduleCalendarMigration extends BaseJavaMigration {
    private static final String SQL = """
            ALTER TABLE ai_scheduled_task ADD COLUMN overlap_policy VARCHAR(8) NOT NULL DEFAULT 'BOTH'
            CHECK (overlap_policy IN ('FIRST', 'BOTH'))
            """;
    private static final String CLOCK = """
            CREATE TABLE storage_clock (
                id INT NOT NULL PRIMARY KEY CHECK (id=1),
                storage_offset VARCHAR(6) NOT NULL
            )
            """;
    private static final String DEFAULT_POLICY =
            "ALTER TABLE ai_scheduled_task ALTER COLUMN overlap_policy SET DEFAULT 'FIRST'";

    @Override
    public Integer getChecksum() {
        CRC32 crc = new CRC32();
        crc.update(SQL.getBytes(StandardCharsets.UTF_8));
        crc.update(DEFAULT_POLICY.getBytes(StandardCharsets.UTF_8));
        crc.update(CLOCK.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute(SQL);
            statement.execute(DEFAULT_POLICY);
            statement.execute(CLOCK);
        }
    }
}
