package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Durable sub-agent terminal notification outbox schema shared between legacy and final chains. */
public final class SubagentNotificationSchema {
    public static final String RESOURCE = "/db/final-schema/subagent-notification.sql";

    private SubagentNotificationSchema() {}

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported subagent notification database");
        }
        if (JdbcSchemaSupport.tableExists(connection, "ai_chat_subagent_notification")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = SubagentNotificationSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum subagent notification schema", failure);
        }
        return (int) crc.getValue();
    }
}
