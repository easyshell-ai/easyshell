package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/** Existing scripts inherit the configured default model without rewriting old reports. */
public abstract class ScheduledAnalysisModelMigration extends BaseJavaMigration {
    private static final String SQL = """
            ALTER TABLE ai_scheduled_task ADD (
                ai_provider VARCHAR(128),
                ai_model VARCHAR(256),
                reasoning_effort VARCHAR(16)
            )
            """;

    @Override
    public Integer getChecksum() {
        var crc = new CRC32();
        crc.update(SQL.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute(SQL);
        }
    }
}
