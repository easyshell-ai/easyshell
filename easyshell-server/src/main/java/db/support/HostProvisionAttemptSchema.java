package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;

/** Adds attempt-level provenance/snapshot columns to the frozen production schema. */
public final class HostProvisionAttemptSchema {
    private static final List<String> COLUMNS = List.of(
            "ALTER TABLE host_provision_attempt ADD COLUMN bootstrap_session_id VARCHAR(36) NULL",
            "ALTER TABLE host_provision_attempt ADD COLUMN takeover_old_agent_id VARCHAR(64) NULL",
            "ALTER TABLE host_provision_attempt ADD COLUMN takeover_backup_cleaned_at TIMESTAMP(6) NULL");

    private HostProvisionAttemptSchema() { }

    public static void install(Connection connection) throws SQLException {
        if (!JdbcSchemaSupport.tableExists(connection, "host_provision_attempt")) return;
        addIfMissing(connection, "bootstrap_session_id", COLUMNS.get(0));
        addIfMissing(connection, "takeover_old_agent_id", COLUMNS.get(1));
        addIfMissing(connection, "takeover_backup_cleaned_at", COLUMNS.get(2));
    }

    private static void addIfMissing(Connection connection, String column, String ddl) throws SQLException {
        if (JdbcSchemaSupport.columnExists(connection, "host_provision_attempt", column)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute(ddl);
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        for (String column : COLUMNS) crc.update((column + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
