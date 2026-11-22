package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/**
 * H-1 tables are installed by their own final migration. They are intentionally not added to
 * {@link FinalSchemaInstaller#FINAL_RESOURCES}, because that list is checksummed by the already
 * released V1_2_0 baseline.
 */
public final class HostSecuritySchema {
    public static final String RESOURCE = "/db/final-schema/security.sql";

    private HostSecuritySchema() {
    }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported host security database");
        }
        if (JdbcSchemaSupport.tableExists(connection, "host_security_scan")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = HostSecuritySchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host security schema", failure);
        }
        return (int) crc.getValue();
    }
}
