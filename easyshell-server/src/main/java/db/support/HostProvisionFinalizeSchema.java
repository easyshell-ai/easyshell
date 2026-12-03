package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;

/** Separate remote result from platform finalization state for uninstall attempts. */
public final class HostProvisionFinalizeSchema {
    private static final List<String> COLUMNS = List.of(
            "ALTER TABLE host_provision_attempt ADD COLUMN finalize_state VARCHAR(24) NULL",
            "ALTER TABLE host_provision_attempt ADD COLUMN finalize_attempts INT NOT NULL DEFAULT 0",
            "ALTER TABLE host_provision_attempt ADD COLUMN finalize_error VARCHAR(128) NULL",
            "ALTER TABLE host_provision_attempt ADD COLUMN finalize_started_at TIMESTAMP(6) NULL");

    private HostProvisionFinalizeSchema() { }

    public static void install(Connection connection) throws SQLException {
        if (!JdbcSchemaSupport.tableExists(connection, "host_provision_attempt")) return;
        addIfMissing(connection, "finalize_state", COLUMNS.get(0));
        addIfMissing(connection, "finalize_attempts", COLUMNS.get(1));
        addIfMissing(connection, "finalize_error", COLUMNS.get(2));
        addIfMissing(connection, "finalize_started_at", COLUMNS.get(3));
    }

    private static void addIfMissing(Connection connection, String column, String ddl) throws SQLException {
        if (JdbcSchemaSupport.columnExists(connection, "host_provision_attempt", column)) return;
        try (Statement statement = connection.createStatement()) { statement.execute(ddl); }
    }

    public static int checksum() {
        var crc = new CRC32();
        for (String column : COLUMNS) crc.update((column + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
