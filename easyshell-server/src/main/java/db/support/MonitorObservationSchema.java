package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class MonitorObservationSchema {
    private static final String RESOURCE = "/db/schema/monitor-observations-v1.sql";

    private MonitorObservationSchema() { }

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = MonitorObservationSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing monitor observation schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum monitor observation schema", failure);
        }
    }
}
