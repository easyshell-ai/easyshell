package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class ClusterRuleCustomSchema {
    private static final String RESOURCE = "/db/schema/cluster-rule-custom-v1.sql";

    private ClusterRuleCustomSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = ClusterRuleCustomSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing custom cluster rule schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum custom cluster rule schema", failure);
        }
    }
}
