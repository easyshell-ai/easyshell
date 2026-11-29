package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Provider connection identity and discovered model catalog; runtime authority for new connections. */
public final class ProviderRegistrySchema {
    private ProviderRegistrySchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_provider_connection ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "display_name VARCHAR(128) NOT NULL,"
                    + "preset VARCHAR(32) NULL,"
                    + "protocol VARCHAR(32) NOT NULL,"
                    + "auth_type VARCHAR(32) NOT NULL,"
                    + "base_url VARCHAR(1000) NULL,"
                    + "credential_ciphertext MEDIUMTEXT NULL,"
                    + "enabled BOOLEAN NOT NULL DEFAULT TRUE,"
                    + "archived_at TIMESTAMP(6) NULL,"
                    + "revision BIGINT NOT NULL DEFAULT 1,"
                    + "discovery_status VARCHAR(16) NULL,"
                    + "discovery_error VARCHAR(200) NULL,"
                    + "last_discovery_at TIMESTAMP(6) NULL,"
                    + "created_by BIGINT NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT ck_provider_protocol CHECK (protocol IN "
                    + "('OPENAI_CHAT_COMPATIBLE','ANTHROPIC_MESSAGES','OLLAMA','GEMINI_COMPATIBLE','GITHUB_COPILOT')),"
                    + "CONSTRAINT ck_provider_auth CHECK (auth_type IN ('API_KEY','NONE','COPILOT_OAUTH')))",
            "CREATE INDEX idx_provider_connection_enabled ON ai_provider_connection(enabled,archived_at,updated_at)",
            "CREATE TABLE ai_provider_model ("
                    + "id BIGINT NOT NULL AUTO_INCREMENT,"
                    + "connection_id VARCHAR(64) NOT NULL,"
                    + "model_id VARCHAR(256) NOT NULL,"
                    + "display_name VARCHAR(256) NULL,"
                    + "source VARCHAR(16) NOT NULL,"
                    + "enabled BOOLEAN NOT NULL DEFAULT TRUE,"
                    + "missing BOOLEAN NOT NULL DEFAULT FALSE,"
                    + "capabilities_json VARCHAR(2000) NULL,"
                    + "context_window INT NULL,"
                    + "max_output_tokens INT NULL,"
                    + "params_json VARCHAR(2000) NULL,"
                    + "first_seen_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "last_seen_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT uk_provider_model UNIQUE(connection_id,model_id),"
                    + "CONSTRAINT ck_provider_model_source CHECK (source IN ('PROVIDER','MANUAL','METADATA')))",
            "CREATE INDEX idx_provider_model_connection ON ai_provider_model(connection_id,enabled,missing,model_id)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported provider registry database");
        }
        try (var statement = connection.createStatement()) {
            for (String sql : DDL) statement.execute(sql);
        }
    }

    public static int checksum() {
        var crc = new java.util.zip.CRC32();
        crc.update(String.join("\n", DDL).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
