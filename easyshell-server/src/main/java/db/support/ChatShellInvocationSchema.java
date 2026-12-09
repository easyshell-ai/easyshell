package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class ChatShellInvocationSchema {
    private static final String RESOURCE = "/db/schema/chat-shell-invocation-v1.sql";

    private ChatShellInvocationSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = ChatShellInvocationSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing chat shell invocation schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum chat shell invocation schema", failure);
        }
    }
}
