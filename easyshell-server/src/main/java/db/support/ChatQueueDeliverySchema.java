package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Additive queue delivery routing. Never edit {@link ChatQueueSchema}: the released
 * legacy V1_2_42 and final V1_2_12 migrations checksum that frozen definition.
 */
public final class ChatQueueDeliverySchema {
    private ChatQueueDeliverySchema() { }

    public static final String TABLE = "ai_chat_queued_message";
    public static final String COLUMN = "delivery";

    public static final List<String> DDL = List.of(
            "ALTER TABLE ai_chat_queued_message ADD COLUMN delivery VARCHAR(16) NOT NULL DEFAULT 'queue'",
            "UPDATE ai_chat_queued_message SET delivery='queue' WHERE delivery IS NULL",
            "ALTER TABLE ai_chat_queued_message ADD CONSTRAINT ck_chat_queue_delivery "
                    + "CHECK (delivery IN ('queue','steer'))",
            "CREATE INDEX idx_chat_queue_session_delivery "
                    + "ON ai_chat_queued_message(session_id,delivery,state,id)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat queue delivery database");
        }
        if (JdbcSchemaSupport.columnExists(connection, TABLE, COLUMN)) return;
        try (var statement = connection.createStatement()) {
            for (String sql : DDL) statement.execute(sql);
        }
    }

    public static int checksum() {
        var crc = new java.util.zip.CRC32();
        crc.update(String.join("\n", DDL).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
