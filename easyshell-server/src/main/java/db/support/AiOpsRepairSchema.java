package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class AiOpsRepairSchema {
    private static final String RESOURCE = "/db/schema/ai-ops-repair-v1.sql";

    private AiOpsRepairSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = AiOpsRepairSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing AI ops repair schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum AI ops repair schema", failure);
        }
    }
}
