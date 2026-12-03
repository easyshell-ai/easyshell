package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;

/** Deleting marker and post-registration verification evidence. */
public final class HostLifecycleRegistrationSchema {
    private static final List<String> COLUMNS = List.of(
            "ALTER TABLE agent ADD COLUMN lifecycle_state VARCHAR(32) NULL",
            "ALTER TABLE host_managed_install ADD COLUMN registration_verified_at TIMESTAMP(6) NULL");

    private HostLifecycleRegistrationSchema() { }

    public static void install(Connection connection) throws SQLException {
        addIfMissing(connection, "agent", "lifecycle_state", COLUMNS.get(0));
        addIfMissing(connection, "host_managed_install", "registration_verified_at", COLUMNS.get(1));
    }

    private static void addIfMissing(Connection connection, String table, String column, String ddl) throws SQLException {
        if (JdbcSchemaSupport.columnExists(connection, table, column)) return;
        try (Statement statement = connection.createStatement()) { statement.execute(ddl); }
    }

    public static int checksum() {
        var crc = new CRC32();
        for (String column : COLUMNS) crc.update((column + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
