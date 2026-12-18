package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

public final class MonitorDispatchSchema {
    private static final String RESOURCE = "/db/schema/monitor-dispatch-v1.sql";

    private MonitorDispatchSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        // The dispatch proof must outlive any attempted cleanup of its parent task.
        boolean h2 = "H2".equals(connection.getMetaData().getDatabaseProductName());
        try (var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE monitor_probe_dispatch DROP "
                    + (h2 ? "CONSTRAINT " : "FOREIGN KEY ") + "fk_monitor_probe_dispatch_task");
            statement.execute("ALTER TABLE monitor_probe_dispatch ADD CONSTRAINT fk_monitor_dispatch_task "
                    + "FOREIGN KEY (task_id) REFERENCES task(id)");
        }
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = MonitorDispatchSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing monitor dispatch schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum monitor dispatch schema", failure);
        }
    }
}
