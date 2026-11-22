package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/**
 * H-4 report snapshots and PDF metadata. The physical definition is shared with the legacy
 * migration so both chains keep the same unique version key and status checks; it is a new
 * resource, so checksum-frozen H-1/H-2/H-3 artifacts remain untouched.
 */
public final class HostSecurityReportSchema {
    public static final String RESOURCE = "/db/final-schema/security-report.sql";

    private HostSecurityReportSchema() {
    }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported host security report database");
        }
        if (JdbcSchemaSupport.tableExists(connection, "host_security_report")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = HostSecurityReportSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host security report schema", failure);
        }
        return (int) crc.getValue();
    }
}
