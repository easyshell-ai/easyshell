package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class AiOpsNativeMonitorSchema {
    private static final String RESOURCE = "/db/schema/ai-ops-native-monitors-v1.sql";

    private AiOpsNativeMonitorSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = AiOpsNativeMonitorSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing AI ops native monitor schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum AI ops native monitor schema", failure);
        }
    }
}
