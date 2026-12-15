package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class ScheduledScriptSchema {
    private static final String RESOURCE = "/db/schema/scheduled-script-v1.sql";

    private ScheduledScriptSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = ScheduledScriptSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing scheduled script schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum scheduled script schema", failure);
        }
    }
}
