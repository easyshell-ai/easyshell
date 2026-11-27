package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.zip.CRC32;

/** Runtime metadata columns shared by the legacy and final Flyway chains. */
public final class AgentRuntimeSchema {
    public static final String RESOURCE = "/db/final-schema/agent-runtime.sql";

    private AgentRuntimeSchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported agent runtime database");
        }
        if (!JdbcSchemaSupport.columnExists(connection, "agent", "runtime_json")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE agent ADD COLUMN runtime_json MEDIUMTEXT NULL");
            }
        }
        if (!JdbcSchemaSupport.columnExists(connection, "agent", "runtime_updated_at")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE agent ADD COLUMN runtime_updated_at TIMESTAMP(6) NULL");
            }
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = AgentRuntimeSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum agent runtime schema", failure);
        }
        return (int) crc.getValue();
    }
}
