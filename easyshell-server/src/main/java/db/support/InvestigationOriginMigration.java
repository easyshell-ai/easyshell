package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.zip.CRC32;

/** A later attempt or the current schedule owner cannot establish a historical launch. */
public abstract class InvestigationOriginMigration extends BaseJavaMigration {
    private record Column(String table, String name, int length) {
        String ddl() {
            String type = length == 0 ? "BIGINT" : "VARCHAR(" + length + ")";
            return "ALTER TABLE " + table + " ADD COLUMN " + name + " " + type + " NULL";
        }
    }

    private static final List<Column> COLUMNS = List.of(
            new Column("host_security_scan", "first_ai_run_id", 64),
            new Column("host_security_scan", "first_ai_turn_id", 64),
            new Column("ai_schedule_occurrence", "trigger_kind", 24),
            new Column("ai_schedule_occurrence", "requested_by", 0));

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
                try (var rows = statement.executeQuery("SELECT " + column.name() + " FROM " + column.table() + " WHERE 1=0")) {
                    var meta = rows.getMetaData();
                    if (meta.isNullable(1) != ResultSetMetaData.columnNullable
                            || meta.getColumnType(1) != (column.length() == 0 ? Types.BIGINT : Types.VARCHAR)
                            || column.length() != 0 && meta.getPrecision(1) != column.length()) {
                        throw new SQLException("Invalid launch column: " + column.table() + "." + column.name());
                    }
                }
            }
        }
    }
}
