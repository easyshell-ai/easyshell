package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/**
 * H-2 script tables are installed by their own final migration. The already released H-1
 * resource and its checksum stay untouched.
 */
public final class HostSecurityScriptSchema {
    public static final String RESOURCE = "/db/final-schema/security-scripts.sql";

    private HostSecurityScriptSchema() {
    }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported host security database");
        }
        if (JdbcSchemaSupport.tableExists(connection, "host_security_script_version")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = HostSecurityScriptSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host security script schema", failure);
        }
        return (int) crc.getValue();
    }
}
