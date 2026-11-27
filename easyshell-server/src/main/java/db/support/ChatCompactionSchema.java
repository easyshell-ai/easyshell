package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Context-compaction checkpoint shared by the legacy and final Flyway chains. */
public final class ChatCompactionSchema {
    public static final String RESOURCE = "/db/final-schema/ai-chat-compaction.sql";

    private ChatCompactionSchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat compaction database");
        }
        if (JdbcSchemaSupport.tableExists(connection, "ai_chat_compaction")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = ChatCompactionSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum chat compaction schema", failure);
        }
        return (int) crc.getValue();
    }
}
