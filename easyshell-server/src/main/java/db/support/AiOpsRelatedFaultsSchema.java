package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class AiOpsRelatedFaultsSchema {
    private static final String RESOURCE = "/db/schema/ai-ops-related-faults-v1.sql";

    private AiOpsRelatedFaultsSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = AiOpsRelatedFaultsSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing AI ops related faults schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum AI ops related faults schema", failure);
        }
    }
}
