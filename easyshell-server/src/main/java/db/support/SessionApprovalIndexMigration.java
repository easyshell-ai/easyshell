package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

/** Index only the exact session candidate. Approval authority remains in the signed provenance. */
public abstract class SessionApprovalIndexMigration extends BaseJavaMigration {
    private static final String INDEX = "idx_task_session_approval";
    private static final List<String> KEYS = List.of("approval_session", "approval_status", "created_at");
    // Use MySQL's canonical syntax and explicit character sets so replay is connection-independent.
    private static final String SESSION = "json_extract(if(json_valid(`provenance_json`),`provenance_json`,"
            + "_utf8mb4'{}'),_utf8mb4'$.sessionId')";
    private static final String VALUE = "json_unquote(" + SESSION + ")";
    private static final String EXPRESSION = "(case when ((json_type(" + SESSION + ") = _utf8mb4'STRING')"
            + " and (length(" + VALUE + ") <= 256)) then cast(" + VALUE + " as char charset binary) end)";
    private static final String COLUMN_DDL = "ALTER TABLE task ADD COLUMN approval_session VARBINARY(256)"
            + " GENERATED ALWAYS AS " + EXPRESSION + " VIRTUAL INVISIBLE, ALGORITHM=INPLACE, LOCK=NONE";
    private static final String INDEX_DDL = "ALTER TABLE task ADD INDEX " + INDEX + " (" + String.join(",", KEYS)
            + "), ALGORITHM=INPLACE, LOCK=NONE";

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        crc.update((COLUMN_DDL + ";" + INDEX_DDL).getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        String dialect = connection.getMetaData().getDatabaseProductName();
        if ("H2".equals(dialect)) return;
        if (!"MySQL".equals(dialect)) throw new SQLException("Unsupported approval database");
        var column = column(connection);
        var index = index(connection);
        if (column == Shape.INVALID || index == Shape.INVALID || (column == Shape.MISSING && index == Shape.VALID)) {
            throw new SQLException("Conflicting session approval schema");
        }
        // MySQL commits each DDL independently. Resume after either step without rebuilding a valid index.
        try (var statement = connection.createStatement()) {
            if (column == Shape.MISSING) statement.execute(COLUMN_DDL);
            if (index == Shape.MISSING) statement.execute(INDEX_DDL);
        }
        if (column(connection) != Shape.VALID || index(connection) != Shape.VALID) {
            throw new SQLException("Invalid session approval schema");
        }
    }

    static void verify(Connection connection, List<String> failures) throws SQLException {
        if (column(connection) != Shape.VALID) failures.add("INVALID_COLUMN:task.approval_session");
        if (index(connection) != Shape.VALID) failures.add("INVALID_INDEX:task." + INDEX);
    }

    private enum Shape { MISSING, VALID, INVALID }

    private static Shape column(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SELECT column_type,extra,generation_expression,is_nullable FROM information_schema.columns
                WHERE table_schema=SCHEMA() AND table_name='task' AND column_name='approval_session'
                """)) {
            if (!rows.next()) return Shape.MISSING;
            String expression = rows.getString(3);
            boolean exact = EXPRESSION.equals(expression) || EXPRESSION.replace("'", "\\'").equals(expression);
            return exact && "varbinary(256)".equals(rows.getString(1)) && "VIRTUAL GENERATED INVISIBLE".equals(rows.getString(2))
                    && "YES".equals(rows.getString(4)) && !rows.next() ? Shape.VALID : Shape.INVALID;
        }
    }

    private static Shape index(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT column_name,sub_part,non_unique,index_type,is_visible,collation FROM information_schema.statistics
                WHERE table_schema=SCHEMA() AND table_name='task' AND index_name=? ORDER BY seq_in_index
                """)) {
            statement.setString(1, INDEX);
            try (var rows = statement.executeQuery()) {
                int position = 0;
                while (rows.next()) {
                    if (position >= KEYS.size() || !KEYS.get(position++).equals(rows.getString(1))
                            || rows.getObject(2) != null || rows.getInt(3) != 1 || !"BTREE".equals(rows.getString(4))
                            || !"YES".equals(rows.getString(5)) || !"A".equals(rows.getString(6))) return Shape.INVALID;
                }
                if (position == 0) return Shape.MISSING;
                return position == KEYS.size() ? Shape.VALID : Shape.INVALID;
            }
        }
    }
}
