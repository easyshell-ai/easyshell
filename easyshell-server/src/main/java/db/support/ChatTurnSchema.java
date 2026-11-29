package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Authoritative chat turn lifecycle table shared by both Flyway chains. */
public final class ChatTurnSchema {
    public static final String RESOURCE = "/db/final-schema/chat-turn-state.sql";

    private ChatTurnSchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat turn database");
        }
        if (JdbcSchemaSupport.tableExists(connection, "ai_chat_turn")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = ChatTurnSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum chat turn schema", failure);
        }
        return (int) crc.getValue();
    }
}
