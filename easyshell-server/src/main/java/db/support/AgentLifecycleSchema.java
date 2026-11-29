package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.zip.CRC32;

/** Bootstrap sessions and per-host config overrides shared by both Flyway chains. */
public final class AgentLifecycleSchema {
    public static final String RESOURCE = "/db/final-schema/agent-lifecycle.sql";

    private AgentLifecycleSchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported agent lifecycle database");
        }
        if (!JdbcSchemaSupport.tableExists(connection, "agent_bootstrap_session")) {
            FinalSchemaInstaller.executeResource(connection, RESOURCE);
        }
        if (!JdbcSchemaSupport.tableExists(connection, "agent_config_override")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE agent_config_override ("
                        + "agent_id VARCHAR(64) NOT NULL, config_json TEXT NOT NULL, "
                        + "updated_by BIGINT NOT NULL, updated_at TIMESTAMP(6) NOT NULL, "
                        + "PRIMARY KEY (agent_id))");
            }
        }
        if (!JdbcSchemaSupport.columnExists(connection, "host_credential", "bootstrap_session_id")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE host_credential ADD COLUMN bootstrap_session_id VARCHAR(36) NULL");
            }
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = AgentLifecycleSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum agent lifecycle schema", failure);
        }
        return (int) crc.getValue();
    }
}
