package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Scan-to-turn binding shared by both Flyway chains. */
public final class HostSecurityTurnBindingSchema {
    public static final String RESOURCE = "/db/final-schema/host-security-turn-binding.sql";

    private HostSecurityTurnBindingSchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported host security turn binding database");
        }
        if (JdbcSchemaSupport.columnExists(connection, "host_security_scan", "ai_turn_id")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = HostSecurityTurnBindingSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host security turn binding schema", failure);
        }
        return (int) crc.getValue();
    }
}
