package db.support;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

public final class AiOpsSchema {
    private static final String RESOURCE = "/db/schema/ai-ops-v1.sql";

    private AiOpsSchema() {}

    public static void install(Connection connection) throws IOException, SQLException {
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
    }

    public static void verify(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            for (String table : List.of("ai_ops_plan", "ai_ops_network_probe", "ai_ops_rule",
                    "ai_ops_rule_change", "ai_ops_rule_instance", "ai_ops_signal_state",
                    "ai_ops_incident", "ai_ops_start")) {
                statement.executeQuery("SELECT * FROM " + table + " WHERE 1=0").close();
            }
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        try (var input = AiOpsSchema.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing AI ops schema");
            crc.update(input.readAllBytes());
            return (int) crc.getValue();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum AI ops schema", failure);
        }
    }
}
