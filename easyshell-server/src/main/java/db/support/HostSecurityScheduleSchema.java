package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/**
 * H-3 extends scheduling with typed security plans, stable occurrences and one active scan per
 * plan. The physical definition is shared with the legacy SQL migration so both chains keep the
 * same columns, check and unique index.
 */
public final class HostSecurityScheduleSchema {
    public static final String RESOURCE = "/db/final-schema/security-schedule.sql";

    private HostSecurityScheduleSchema() {
    }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported host security schedule database");
        }
        if (JdbcSchemaSupport.columnExists(connection, "ai_scheduled_task", "definition_version")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = HostSecurityScheduleSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host security schedule schema", failure);
        }
        return (int) crc.getValue();
    }
}
