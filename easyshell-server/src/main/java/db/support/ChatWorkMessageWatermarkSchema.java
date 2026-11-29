package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Message-id watermark avoids comparing app-clock message timestamps with DB/run timestamps. */
public final class ChatWorkMessageWatermarkSchema {
    private ChatWorkMessageWatermarkSchema() { }

    public static final List<String> DDL = List.of(
            "ALTER TABLE ai_chat_work_state ADD COLUMN last_viewed_message_id BIGINT NULL"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat work watermark database");
        }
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
