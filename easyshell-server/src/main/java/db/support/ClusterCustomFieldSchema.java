package db.support;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Cluster custom field definitions and membership values shared by both Flyway chains. */
public final class ClusterCustomFieldSchema {
    public static final String RESOURCE = "/db/final-schema/cluster-custom-fields.sql";

    private ClusterCustomFieldSchema() { }

    public static void install(Connection connection) throws SQLException, IOException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported cluster custom field database");
        }
        if (!JdbcSchemaSupport.tableExists(connection, "cluster_custom_field")
                || !JdbcSchemaSupport.tableExists(connection, "cluster_agent_field")) {
            FinalSchemaInstaller.executeResource(connection, RESOURCE);
        }
    }

    public static int checksum() {
        var crc = new CRC32();
        try (InputStream in = ClusterCustomFieldSchema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(in.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum cluster custom field schema", failure);
        }
        return (int) crc.getValue();
    }
}
