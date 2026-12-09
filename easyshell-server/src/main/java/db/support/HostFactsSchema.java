package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Shared version-one schema for the two Flyway locations. */
public final class HostFactsSchema {
    private static final String RESOURCE = "/db/schema/host-facts-v1.sql";

    private HostFactsSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = HostFactsSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(input.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host facts schema", failure);
        }
        return (int) crc.getValue();
    }
}
