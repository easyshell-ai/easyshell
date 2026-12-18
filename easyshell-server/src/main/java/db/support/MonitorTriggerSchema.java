package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class MonitorTriggerSchema {
    private static final String RESOURCE = "/db/schema/monitor-triggers-v1.sql";

    private MonitorTriggerSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = MonitorTriggerSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing monitor trigger schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum monitor trigger schema", failure);
        }
    }
}
