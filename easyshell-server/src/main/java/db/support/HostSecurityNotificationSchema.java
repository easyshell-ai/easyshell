package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/**
 * H-3B notification outbox and waiting-expiry states. The physical definition is shared with
 * the legacy SQL migration so both chains keep the same table, unique key and checks; it is a
 * new resource, so the checksum-frozen H-1/H-3A artifacts stay untouched.
 */
public final class HostSecurityNotificationSchema {
    public static final String RESOURCE = "/db/final-schema/security-notification.sql";

    private HostSecurityNotificationSchema() {
    }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported host security notification database");
        }
        if (JdbcSchemaSupport.tableExists(connection, "host_security_notification")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = HostSecurityNotificationSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host security notification schema", failure);
        }
        return (int) crc.getValue();
    }
}
