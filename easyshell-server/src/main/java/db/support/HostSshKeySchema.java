package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Per-host SSH host key pin shared by the final migration chain. */
public final class HostSshKeySchema {
    public static final String RESOURCE = "/db/final-schema/host-ssh-key.sql";

    private HostSshKeySchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = HostSshKeySchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum host SSH key schema", failure);
        }
        return (int) crc.getValue();
    }
}
