package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** An admission receipt outlives the editable queue row. Never retain the submitted text or key. */
public abstract class ChatDeliveryReceiptMigration extends BaseJavaMigration {
    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS ai_chat_delivery_receipt (
                key_digest CHAR(64) NOT NULL PRIMARY KEY,
                actor_id BIGINT NOT NULL,
                session_generation BIGINT NOT NULL,
                session_id VARCHAR(64) NOT NULL,
                request_digest CHAR(64) NOT NULL,
                queue_item_id BIGINT NOT NULL UNIQUE,
                delivery VARCHAR(16) NOT NULL,
                created_epoch_us BIGINT NOT NULL,
                CONSTRAINT ck_chat_receipt_delivery CHECK (delivery IN ('queue','steer'))
            )
            """;
    private static final String INDEX = """
            CREATE INDEX idx_chat_session_owner_parent ON ai_chat_session(user_id,parent_session_id,id)
            """;
    // NULL on an upgraded SENDING row means unknown ownership, never a legacy client grant.
    private static final String CLAIM = "ALTER TABLE ai_chat_queued_message ADD COLUMN claim_token VARCHAR(36) NULL";
    // Old public and dispatcher keys shared a namespace. Do not fabricate proof for either.
    private static final String BINDING = "ALTER TABLE ai_chat_submission ADD COLUMN queue_binding CHAR(64) NULL";

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        crc.update(DDL.getBytes(StandardCharsets.UTF_8));
        crc.update(INDEX.getBytes(StandardCharsets.UTF_8));
        crc.update(CLAIM.getBytes(StandardCharsets.UTF_8));
        crc.update(BINDING.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        try (var statement = connection.createStatement()) {
            statement.execute(DDL);
            if (!JdbcSchemaSupport.indexExists(connection, "ai_chat_session", "idx_chat_session_owner_parent")) {
                statement.execute(INDEX);
            }
            if (!JdbcSchemaSupport.columnExists(connection, "ai_chat_queued_message", "claim_token")) {
                statement.execute(CLAIM);
            }
            if (!JdbcSchemaSupport.columnExists(connection, "ai_chat_submission", "queue_binding")) {
                statement.execute(BINDING);
            }
        }
        // A previous MySQL attempt may have committed some DDL before a restart.
        if (!FinalSchemaContract.hasIndex(connection, "ai_chat_session", "idx_chat_session_owner_parent",
                false, java.util.List.of("user_id", "parent_session_id", "id"))) {
            throw new SQLException("Invalid chat session owner index");
        }
    }
}
