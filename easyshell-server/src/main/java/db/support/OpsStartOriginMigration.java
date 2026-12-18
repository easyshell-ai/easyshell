package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.zip.CRC32;

/** An old session name or a later configuration cannot establish the original launch. */
public abstract class OpsStartOriginMigration extends BaseJavaMigration {
    private record Column(String table, String name, int length) {
        String ddl() {
            String type = length == 0 ? "BIGINT" : "VARCHAR(" + length + ")";
            return "ALTER TABLE " + table + " ADD COLUMN " + name + " " + type + " NULL";
        }
    }

    private static final List<Column> COLUMNS = List.of(
            new Column("ai_ops_start", "trigger_kind", 24),
            new Column("ai_ops_start", "requested_by", 0),
            new Column("ai_ops_start", "wake_version", 0),
            new Column("ai_ops_plan_submission", "submitted_version", 0),
            new Column("ai_ops_plan_submission", "configuration_session_id", 64));

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        for (var column : COLUMNS) crc.update(column.ddl().getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        try (var statement = connection.createStatement()) {
            for (var column : COLUMNS) {
                if (!JdbcSchemaSupport.columnExists(connection, column.table(), column.name())) {
                    statement.execute(column.ddl());
                }
                // MySQL may have committed a subset of the DDL on an earlier attempt.
                try (var rows = statement.executeQuery("SELECT " + column.name() + " FROM " + column.table() + " WHERE 1=0")) {
                    var meta = rows.getMetaData();
                    if (meta.isNullable(1) != ResultSetMetaData.columnNullable
                            || meta.getColumnType(1) != (column.length() == 0 ? Types.BIGINT : Types.VARCHAR)
                            || column.length() != 0 && meta.getPrecision(1) != column.length()) {
                        throw new SQLException("Invalid operations origin column: " + column.table() + "." + column.name());
                    }
                }
            }
        }
    }
}
