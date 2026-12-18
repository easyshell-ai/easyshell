package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

/** References only. Historical roles and current business owners cannot prove how an input arrived. */
public abstract class ChatInputMigration extends BaseJavaMigration {
    private static final String TABLE = """
            CREATE TABLE IF NOT EXISTS ai_chat_input (
                id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                session_id VARCHAR(64) NOT NULL,
                run_id VARCHAR(64) NULL,
                execution_user_id BIGINT NOT NULL,
                requested_by BIGINT NULL,
                input_kind VARCHAR(32) NOT NULL,
                delivery VARCHAR(16) NOT NULL,
                source_ref VARCHAR(256) NULL,
                message_id BIGINT NULL UNIQUE,
                queue_item_id BIGINT NULL UNIQUE,
                offered_as VARCHAR(16) NULL,
                send_now BOOLEAN NULL,
                continuation_id VARCHAR(64) NULL UNIQUE,
                decision VARCHAR(32) NULL,
                created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                CONSTRAINT ck_chat_input_reference CHECK (
                    (delivery='DECISION' AND decision IS NOT NULL AND source_ref IS NOT NULL
                        AND message_id IS NULL AND queue_item_id IS NULL)
                    OR (delivery IN ('DIRECT','QUEUE','STEER','HISTORY') AND decision IS NULL
                        AND message_id IS NOT NULL AND continuation_id IS NULL
                        AND ((delivery='DIRECT' AND queue_item_id IS NULL)
                            OR (delivery<>'DIRECT' AND queue_item_id IS NOT NULL))
                        AND ((delivery='HISTORY' AND run_id IS NULL)
                            OR (delivery<>'HISTORY' AND run_id IS NOT NULL))))
            )
            """;
    private record Addition(String name, String ddl) {}
    private static final List<Addition> QUEUE_COLUMNS = List.of(
            new Addition("offered_as", "ALTER TABLE ai_chat_queued_message ADD COLUMN offered_as VARCHAR(16) NULL"),
            new Addition("send_now", "ALTER TABLE ai_chat_queued_message ADD COLUMN send_now BOOLEAN NULL"));
    private static final List<Addition> INDEXES = List.of(
            new Addition("idx_chat_input_session", "CREATE INDEX idx_chat_input_session ON ai_chat_input(session_id,id)"),
            new Addition("idx_chat_input_run", "CREATE INDEX idx_chat_input_run ON ai_chat_input(run_id,id)"));

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        crc.update(TABLE.getBytes(StandardCharsets.UTF_8));
        for (var column : QUEUE_COLUMNS) crc.update(column.ddl().getBytes(StandardCharsets.UTF_8));
        for (var index : INDEXES) crc.update(index.ddl().getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        try (var statement = connection.createStatement()) {
            statement.execute(TABLE);
            for (var column : QUEUE_COLUMNS) {
                if (!JdbcSchemaSupport.columnExists(connection, "ai_chat_queued_message", column.name())) {
                    statement.execute(column.ddl());
                }
            }
            for (var index : INDEXES) {
                if (!JdbcSchemaSupport.indexExists(connection, "ai_chat_input", index.name())) statement.execute(index.ddl());
            }
        }
        var failures = FinalSchemaContract.verifyChatInputs(connection);
        if (!failures.isEmpty()) throw new SQLException("Invalid chat input schema: " + failures);
    }
}
