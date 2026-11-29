package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.zip.CRC32;

/** Shell probe columns and alert state shared by both Flyway chains. */
public final class MonitorShellSchema {
    public static final String RESOURCE = "/db/final-schema/monitor-shell.sql";

    private MonitorShellSchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (JdbcSchemaSupport.columnExists(connection, "monitor_probe", "alert_state")) return;
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported monitor shell database");
        }
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
        // Allow SHELL as a probe kind on both dialects. The original 1.2.62 constraint is
        // deliberately replaced by a new version rather than edited in place.
        String drop = "MySQL".equalsIgnoreCase(dialect)
                ? "ALTER TABLE monitor_probe DROP CHECK ck_monitor_probe_kind"
                : "ALTER TABLE monitor_probe DROP CONSTRAINT ck_monitor_probe_kind";
        try (Statement statement = connection.createStatement()) {
            try { statement.execute(drop); } catch (SQLException absent) { /* already replaced */ }
            statement.execute("ALTER TABLE monitor_probe ADD CONSTRAINT ck_monitor_probe_kind "
                    + "CHECK (kind IN ('PING','TCP','HTTP','BANDWIDTH','SHELL'))");
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = MonitorShellSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum monitor shell schema", failure);
        }
        return (int) crc.getValue();
    }
}
