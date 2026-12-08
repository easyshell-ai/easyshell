package db.support;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class ScriptSupportedOSSchema {
    private static final String ADD_COLUMN =
            "ALTER TABLE script ADD COLUMN supported_os VARCHAR(1055) NOT NULL DEFAULT ''";

    private ScriptSupportedOSSchema() {}

    public static int checksum() {
        var crc = new CRC32();
        crc.update(ADD_COLUMN.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    public static void install(Connection connection) throws SQLException {
        if (JdbcSchemaSupport.columnExists(connection, "script", "supported_os")) return;
        try (var statement = connection.createStatement()) {
            statement.executeUpdate(ADD_COLUMN);
        }
    }
}
