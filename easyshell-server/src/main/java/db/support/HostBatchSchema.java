package db.support;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

public final class HostBatchSchema {
    private HostBatchSchema() { }

    private static final String RUNTIME = "ALTER TABLE agent ADD COLUMN runtime_generation BIGINT NULL";
    private static final String OPERATION = """
            CREATE TABLE IF NOT EXISTS host_batch_operation (
                id VARCHAR(36) NOT NULL PRIMARY KEY,
                actor_id BIGINT NOT NULL,
                session_generation BIGINT NOT NULL,
                session_token_id VARCHAR(36) NOT NULL,
                action VARCHAR(32) NOT NULL,
                values_json TEXT NOT NULL,
                suggested_url VARCHAR(512) NULL,
                created_at DATETIME(6) NOT NULL,
                expires_at DATETIME(6) NOT NULL,
                confirmed_at DATETIME(6) NULL,
                expanded_at DATETIME(6) NULL,
                INDEX idx_host_batch_actor (actor_id, confirmed_at)
            ) ENGINE=InnoDB
            """;
    private static final String TARGET = """
            CREATE TABLE IF NOT EXISTS host_batch_target (
                batch_id VARCHAR(36) NOT NULL,
                position INTEGER NOT NULL,
                target_key VARCHAR(80) NOT NULL,
                agent_id VARCHAR(64) NULL,
                credential_id BIGINT NULL,
                label VARCHAR(128) NOT NULL,
                ip VARCHAR(64) NULL,
                generation BIGINT NULL,
                applicability VARCHAR(16) NOT NULL,
                preview_reason VARCHAR(64) NULL,
                current_url VARCHAR(512) NULL,
                canary BOOLEAN NOT NULL DEFAULT FALSE,
                fingerprint VARCHAR(64) NOT NULL,
                status VARCHAR(24) NOT NULL,
                reason VARCHAR(64) NULL,
                reference_type VARCHAR(32) NULL,
                reference_id VARCHAR(128) NULL,
                claimed_at DATETIME(6) NULL,
                retryable BOOLEAN NOT NULL DEFAULT FALSE,
                PRIMARY KEY (batch_id, position),
                CONSTRAINT uq_host_batch_target UNIQUE (batch_id, target_key),
                CONSTRAINT fk_host_batch_target_operation FOREIGN KEY (batch_id) REFERENCES host_batch_operation(id),
                INDEX idx_host_batch_config_evidence (agent_id, generation, status)
            ) ENGINE=InnoDB
            """;

    public static int checksum() {
        var crc = new CRC32();
        for (String statement : List.of(RUNTIME, OPERATION, TARGET)) {
            crc.update(statement.getBytes(StandardCharsets.UTF_8));
        }
        return (int) crc.getValue();
    }

    public static void install(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            if (!JdbcSchemaSupport.columnExists(connection, "agent", "runtime_generation")) {
                statement.executeUpdate(RUNTIME);
            }
            statement.executeUpdate(OPERATION);
            statement.executeUpdate(TARGET);
        }
    }
}
