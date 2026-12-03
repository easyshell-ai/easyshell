package db.support;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

public final class HostLifecycleProofSchema {
    private static final List<String> DDL = List.of(
            "ALTER TABLE host_provision_attempt ADD COLUMN reconnect_proof_sha256 VARCHAR(64) NULL",
            "ALTER TABLE host_provision_attempt ADD COLUMN reconnect_verified_at TIMESTAMP(6) NULL",
            "ALTER TABLE host_provision_attempt ADD COLUMN reconnect_generation BIGINT NULL",
            "ALTER TABLE agent_bootstrap_session ADD COLUMN reconnect_proof_sha256 VARCHAR(64) NULL",
            "ALTER TABLE agent_bootstrap_session ADD COLUMN installer_verified_at TIMESTAMP(6) NULL",
            "ALTER TABLE agent_bootstrap_session ADD COLUMN reconnect_verified_at TIMESTAMP(6) NULL",
            "ALTER TABLE host_credential ADD COLUMN lifecycle_session_id VARCHAR(36) NULL");

    private HostLifecycleProofSchema() { }

    public static void install(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            for (String ddl : DDL) {
                String[] parts = ddl.split(" ");
                if (!JdbcSchemaSupport.columnExists(connection, parts[2], parts[5])) statement.execute(ddl);
            }
        }
    }

    public static int checksum() {
        var checksum = new CRC32();
        for (String ddl : DDL) checksum.update((ddl + "\n").getBytes(StandardCharsets.UTF_8));
        return (int) checksum.getValue();
    }
}
