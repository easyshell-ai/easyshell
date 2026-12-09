package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class ClusterRuleSchema {
    private static final String RESOURCE = "/db/schema/cluster-rules-v1.sql";

    private ClusterRuleSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = ClusterRuleSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum cluster rule schema", failure);
        }
    }
}
