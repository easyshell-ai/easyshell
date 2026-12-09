package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class HostInventorySchema {
    private static final String RESOURCE = "/db/schema/host-inventory-v1.sql";

    private HostInventorySchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = HostInventorySchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing host inventory schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host inventory schema", failure);
        }
    }
}
