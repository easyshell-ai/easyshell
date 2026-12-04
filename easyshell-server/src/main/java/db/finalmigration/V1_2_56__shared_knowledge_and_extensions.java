package db.finalmigration;

import db.support.FinalSchemaContract;
import db.support.WorkspaceSharedExtensionsSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.SQLException;

/** The only release step after v2.0.3; an existing preview keeps its recorded checksums. */
public class V1_2_56__shared_knowledge_and_extensions extends BaseJavaMigration {
    @Override public Integer getChecksum() { return WorkspaceSharedExtensionsSchema.sharedChecksum(); }

    @Override public void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        String history = context.getConfiguration().getTable();
        if (!history.matches("[A-Za-z0-9_]+")) throw new SQLException("Unsupported schema history table name");
        boolean preview;
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM `" + history + "` WHERE version='1.2.55' "
                     + "AND description='workspace shared extensions' AND success=TRUE")) {
            preview = rows.next() && rows.getInt(1) == 1;
        }
        WorkspaceSharedExtensionsSchema.installShared(connection, preview);
        var failures = FinalSchemaContract.verify(connection);
        if (!failures.isEmpty()) throw new SQLException("WORKSPACE_SCHEMA_INVALID: " + failures);
    }
}
