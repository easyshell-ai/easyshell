package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.zip.CRC32;

/** Durable queue for post-authentication Agent work that must not affect the auth response. */
public final class RegistrationPostProcessSchema {
    private static final List<String> DDL = List.of(
            "CREATE TABLE IF NOT EXISTS host_registration_post_process ("
                    + "id VARCHAR(36) NOT NULL PRIMARY KEY,"
                    + "agent_id VARCHAR(64) NOT NULL,"
                    + "installation_proof VARCHAR(64) NOT NULL,"
                    + "state VARCHAR(24) NOT NULL,"
                    + "attempts INT NOT NULL DEFAULT 0,"
                    + "last_error VARCHAR(128) NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL,"
                    + "updated_at TIMESTAMP(6) NOT NULL)",
            "CREATE UNIQUE INDEX uk_host_registration_post_process ON host_registration_post_process(agent_id, installation_proof)",
            "CREATE INDEX idx_host_registration_post_process_state ON host_registration_post_process(state, updated_at)");

    private RegistrationPostProcessSchema() { }

    public static void install(Connection connection) throws SQLException {
        if (JdbcSchemaSupport.tableExists(connection, "host_registration_post_process")) return;
        try (Statement statement = connection.createStatement()) {
            for (String ddl : DDL) statement.execute(ddl);
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        for (String ddl : DDL) crc.update((ddl + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
