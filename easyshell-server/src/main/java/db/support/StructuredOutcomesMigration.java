package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.zip.CRC32;

/** Legacy messages and extracted text do not establish outcomes, event payloads or PDF page coverage. */
public abstract class StructuredOutcomesMigration extends BaseJavaMigration {
    private record Column(String table, String name, String type) {
        String key() { return table + "." + name; }
        String ddl() { return "ALTER TABLE " + table + " ADD COLUMN " + name + " " + type + " NULL"; }
    }

    private static final List<Column> COLUMNS = List.of(
            new Column("workflow_node_run", "error_code", "VARCHAR(128)"),
            new Column("host_security_notification", "delivery_receipt_json", "TEXT"),
            new Column("ai_chat_attachment", "parse_status", "VARCHAR(32)"),
            new Column("ai_chat_attachment", "text_pages", "INT"),
            new Column("ai_chat_attachment", "total_pages", "INT"),
            new Column("ai_ops_notice", "event_json", "TEXT"),
            new Column("ai_chat_notification", "event_json", "TEXT"));

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        for (var column : COLUMNS) crc.update(column.ddl().getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        install(context.getConnection());
    }

    static void install(Connection connection) throws SQLException {
        // MySQL can commit any prefix of these changes before Flyway records success.
        var failures = new ArrayList<String>();
        var missing = inspect(connection, failures);
        if (!failures.isEmpty()) throw conflict(failures);
        if (missing.isEmpty()) return;
        try (var statement = connection.createStatement()) {
            for (var column : missing) statement.execute(column.ddl());
        }
        verify(connection, failures);
        if (!failures.isEmpty()) throw conflict(failures);
    }

    private static SQLException conflict(List<String> failures) {
        return new SQLException("STRUCTURED_OUTCOMES_SCHEMA:" + String.join(",", failures), "45000");
    }

    static void verify(Connection connection, List<String> failures) throws SQLException {
        // The standard profile also inventories the complete attachment table.
        for (var column : inspect(connection, failures)) {
            String failure = "MISSING_COLUMN:" + column.key();
            if (!failures.contains(failure)) failures.add(failure);
        }
    }

    private static List<Column> inspect(Connection connection, List<String> failures) throws SQLException {
        String metadata = switch (connection.getMetaData().getDatabaseProductName()) {
            case "MySQL" -> "UPPER(column_type), extra=''";
            // H2 in MySQL mode exposes TEXT as an unbounded CHARACTER VARYING.
            case "H2" -> """
                    CASE UPPER(data_type)
                        WHEN 'INTEGER' THEN 'INT'
                        WHEN 'CHARACTER VARYING' THEN CASE WHEN character_maximum_length=1000000000 THEN 'TEXT'
                            ELSE CONCAT('VARCHAR(',character_maximum_length,')') END
                    END, is_generated='NEVER' AND is_identity='NO' AND is_visible AND column_on_update IS NULL
                    """;
            default -> throw new SQLException("STRUCTURED_OUTCOMES_DIALECT", "45000");
        };
        String query = """
                SELECT LOWER(table_name), LOWER(column_name), is_nullable, column_default, %s
                FROM information_schema.columns WHERE table_schema=SCHEMA()
                  AND LOWER(table_name) IN ('workflow_node_run','host_security_notification','ai_chat_attachment',
                                            'ai_ops_notice','ai_chat_notification')
                """.formatted(metadata);
        var installed = new HashMap<String, String>();
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
            while (rows.next()) {
                String key = rows.getString(1) + "." + rows.getString(2);
                boolean valid = "YES".equals(rows.getString(3)) && rows.getString(4) == null && rows.getBoolean(6);
                installed.put(key, valid && !installed.containsKey(key) ? rows.getString(5) : null);
            }
        }
        var missing = new ArrayList<Column>();
        for (var column : COLUMNS) {
            if (!installed.containsKey(column.key())) missing.add(column);
            else if (!column.type().equals(installed.get(column.key()))) failures.add("INVALID_COLUMN:" + column.key());
        }
        return missing;
    }
}
