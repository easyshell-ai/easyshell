package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Authorization/runtime fingerprint split shared by both Flyway chains. */
public final class ChatContinuationFingerprintSchema {
    public static final String RESOURCE = "/db/final-schema/chat-continuation-fingerprint.sql";

    private ChatContinuationFingerprintSchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported chat continuation fingerprint database");
        }
        if (JdbcSchemaSupport.columnExists(connection, "ai_chat_continuation", "authorization_digest")) return;
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = ChatContinuationFingerprintSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum chat continuation fingerprint schema", failure);
        }
        return (int) crc.getValue();
    }
}
