package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.zip.CRC32;

/** An ordinal identifies a form within a submission; step_key remains the domain type. */
public abstract class BusinessDraftOrdinalMigration extends BaseJavaMigration {
    private static final String ALTER = "ALTER TABLE ai_chat_business_draft ";
    private static final String ADD = ALTER + "ADD COLUMN step_ordinal INT NULL";
    private static final String REQUIRED = ALTER + "MODIFY COLUMN step_ordinal INT NOT NULL";
    private static final String POSITIVE = ALTER + "ADD CONSTRAINT ck_business_draft_ordinal CHECK (step_ordinal > 0)";
    private static final String UNIQUE = ALTER + "ADD CONSTRAINT uk_business_draft_ordinal UNIQUE(actor_id,submission_digest,step_ordinal)";
    private static final String DROP_H2 = ALTER + "DROP CONSTRAINT uk_business_draft_step";
    private static final String DROP_MYSQL = ALTER + "DROP INDEX uk_business_draft_step";
    private static final List<String> OLD = List.of("actor_id", "submission_digest", "step_key");
    private static final List<String> SLOT = List.of("actor_id", "submission_digest", "step_ordinal");
    private static final List<String> RESULT = List.of("step_key", "business_id");
    private static final String PAGE = """
            SELECT d.id, d.step_ordinal, (SELECT COUNT(*) FROM ai_chat_business_draft p
                WHERE p.actor_id=d.actor_id AND p.submission_digest=d.submission_digest AND p.id<=d.id)
            FROM ai_chat_business_draft d WHERE d.id>=? ORDER BY d.id LIMIT 128
            """;
    private static final String ASSIGN = "UPDATE ai_chat_business_draft SET step_ordinal=? WHERE id=? AND step_ordinal IS NULL";

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        crc.update(String.join("\n", ADD, PAGE, ASSIGN, REQUIRED, POSITIVE, UNIQUE, DROP_H2, DROP_MYSQL)
                .getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        install(context.getConnection());
    }

    static void install(Connection connection) throws SQLException {
        boolean h2 = isH2(connection);
        var column = column(connection, h2);
        var check = check(connection, h2);
        var keys = uniqueKeys(connection, h2);
        if (column == Column.INVALID || check == Check.INVALID || !keys.full().contains(RESULT)) {
            throw new SQLException("BUSINESS_DRAFT_ORDINAL_CONFLICT", "45000");
        }
        // MySQL can commit each DDL before the Flyway history entry. Never renumber live slots on replay.
        try (var statement = connection.createStatement()) {
            if (column == Column.MISSING) statement.execute(ADD);
            if (column != Column.REQUIRED) {
                backfill(connection);
                statement.execute(REQUIRED);
            }
            if (check == Check.MISSING) statement.execute(POSITIVE);
            if (!keys.full().contains(SLOT)) statement.execute(UNIQUE);
            if (keys.full().contains(OLD)) statement.execute(h2 ? DROP_H2 : DROP_MYSQL);
        }
        var failures = new ArrayList<String>();
        verify(connection, failures);
        if (!failures.isEmpty()) throw new SQLException(String.join(",", failures), "45000");
    }

    // The old unique key bounds each count by the form types in one submission. Use database
    // equality for the digest, including when a submission spans pages or an interrupted batch.
    private static void backfill(Connection connection) throws SQLException {
        try (var page = connection.prepareStatement(PAGE); var assign = connection.prepareStatement(ASSIGN)) {
            long cursor = Long.MIN_VALUE;
            while (true) {
                page.setLong(1, cursor);
                try (var rows = page.executeQuery()) {
                    if (!rows.next()) return;
                    do {
                        cursor = rows.getLong(1);
                        int ordinal = rows.getInt(3);
                        int existing = rows.getInt(2);
                        if (!rows.wasNull()) {
                            if (existing != ordinal) throw new SQLException("BUSINESS_DRAFT_ORDINAL_CONFLICT", "45000");
                            continue;
                        }
                        assign.setInt(1, ordinal);
                        assign.setLong(2, cursor);
                        assign.addBatch();
                    } while (rows.next());
                }
                for (int updated : assign.executeBatch()) {
                    if (updated != 1 && updated != Statement.SUCCESS_NO_INFO) {
                        throw new SQLException("BUSINESS_DRAFT_ORDINAL_CHANGED", "45000");
                    }
                }
                if (cursor == Long.MAX_VALUE) return;
                cursor++;
            }
        }
    }

    static void verify(Connection connection, List<String> failures) throws SQLException {
        boolean h2 = isH2(connection);
        var column = column(connection, h2);
        if (column != Column.MISSING && column != Column.REQUIRED) {
            failures.add("INVALID_COLUMN:ai_chat_business_draft.step_ordinal");
        }
        var check = check(connection, h2);
        if (check != Check.VALID) failures.add(check + "_CHECK:ai_chat_business_draft.ck_business_draft_ordinal");
        var keys = uniqueKeys(connection, h2);
        for (var required : List.of(SLOT, RESULT)) {
            if (!keys.full().contains(required)) {
                failures.add("MISSING_UNIQUE_SLOT:ai_chat_business_draft." + String.join(",", required));
            }
        }
        if (keys.legacy()) {
            failures.add("LEGACY_UNIQUE_SLOT:ai_chat_business_draft.actor_id,submission_digest,step_key");
        }
    }

    private static boolean isH2(Connection connection) throws SQLException {
        return switch (connection.getMetaData().getDatabaseProductName()) {
            case "H2" -> true;
            case "MySQL" -> false;
            default -> throw new SQLException("BUSINESS_DRAFT_ORDINAL_DIALECT", "45000");
        };
    }

    private enum Column { MISSING, NULLABLE, REQUIRED, INVALID }

    private static Column column(Connection connection, boolean h2) throws SQLException {
        String query = """
                SELECT is_nullable, column_default, %s FROM information_schema.columns
                WHERE table_schema=SCHEMA() AND LOWER(table_name)='ai_chat_business_draft' AND LOWER(column_name)='step_ordinal'
                """.formatted(h2 ? "data_type, is_generated" : "column_type, extra");
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
            if (!rows.next()) return Column.MISSING;
            boolean valid = rows.getString(2) == null && (h2
                    ? "INTEGER".equalsIgnoreCase(rows.getString(3)) && "NEVER".equals(rows.getString(4))
                    : "int".equals(rows.getString(3)) && "".equals(rows.getString(4)));
            if (!valid) return Column.INVALID;
            return "NO".equals(rows.getString(1)) ? Column.REQUIRED : Column.NULLABLE;
        }
    }

    private enum Check { MISSING, VALID, INVALID }

    private static Check check(Connection connection, boolean h2) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SELECT t.enforced, c.check_clause FROM information_schema.table_constraints t
                JOIN information_schema.check_constraints c
                  ON t.constraint_schema=c.constraint_schema AND t.constraint_name=c.constraint_name
                WHERE t.table_schema=SCHEMA() AND t.constraint_type='CHECK' AND LOWER(t.table_name)='ai_chat_business_draft'
                    AND LOWER(t.constraint_name)='ck_business_draft_ordinal'
                """)) {
            if (!rows.next()) return Check.MISSING;
            String expected = h2 ? "\"step_ordinal\" > 0" : "(`step_ordinal` > 0)";
            return "YES".equals(rows.getString(1)) && expected.equalsIgnoreCase(rows.getString(2)) && !rows.next()
                    ? Check.VALID : Check.INVALID;
        }
    }

    private record Keys(List<List<String>> full, boolean legacy) {}

    private static Keys uniqueKeys(Connection connection, boolean h2) throws SQLException {
        String query = h2 ? """
                SELECT index_name, LOWER(column_name), NULL FROM information_schema.index_columns
                WHERE table_schema=SCHEMA() AND LOWER(table_name)='ai_chat_business_draft' AND is_unique
                ORDER BY index_name, ordinal_position
                """ : """
                SELECT index_name, LOWER(column_name), sub_part FROM information_schema.statistics
                WHERE table_schema=SCHEMA() AND table_name='ai_chat_business_draft' AND non_unique=0
                ORDER BY index_name, seq_in_index
                """;
        var keys = new HashMap<String, List<String>>();
        var prefixes = new HashSet<String>();
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
            while (rows.next()) {
                String index = rows.getString(1);
                keys.computeIfAbsent(index, ignored -> new ArrayList<>()).add(rows.getString(2));
                if (rows.getObject(3) != null) prefixes.add(index);
            }
        }
        // Prefix keys cannot satisfy the contract, but a prefix on the old slot still blocks repeats.
        boolean legacy = keys.values().stream().anyMatch(key -> key.size() == OLD.size() && key.containsAll(OLD));
        keys.keySet().removeAll(prefixes);
        return new Keys(List.copyOf(keys.values()), legacy);
    }
}
