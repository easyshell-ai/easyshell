package db.previewmigration;

import db.support.FinalSchemaContract;
import db.support.WorkspaceSharedExtensionsSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.SQLException;

/** One release migration from v2.0.3. Preview installations opt into their existing history. */
public class V1_2_55__workspace_shared_extensions extends BaseJavaMigration {
    @Override public Integer getChecksum() { return WorkspaceSharedExtensionsSchema.checksum(); }

    @Override public void migrate(Context context) throws SQLException {
        Connection connection = context.getConnection();
        if (!completedPreview(context)) {
            WorkspaceSharedExtensionsSchema.install(connection);
        }
        var failures = FinalSchemaContract.verify(connection, true);
        if (!failures.isEmpty()) throw new SQLException("WORKSPACE_SCHEMA_INVALID: " + failures);
    }

    private boolean completedPreview(Context context) throws SQLException {
        // Flyway validates the old checksums before execution when db/previewmigration is selected.
        String historyTable = context.getConfiguration().getTable();
        if (!historyTable.matches("[A-Za-z0-9_]+")) throw new SQLException("Unsupported schema history table name");
        try (var statement = context.getConnection().createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM `" + historyTable + "` WHERE version='1.2.54' "
                     + "AND description='shared knowledge bases' AND success=TRUE")) {
            return rows.next() && rows.getInt(1) == 1;
        }
    }
}
