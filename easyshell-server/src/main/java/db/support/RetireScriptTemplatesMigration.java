package db.support;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;

/** Only retire unchanged starter scripts. Stored snapshots and user copies are never rewritten. */
public abstract class RetireScriptTemplatesMigration extends BaseJavaMigration {
    // SHA-256 of the original UTF-8 name, description and body separated by NUL bytes.
    private static final List<String> ORIGINALS = List.of(
            "454d2a44d572434719827f462c81fc62a3bb8cb631de13ef0f1ee5317c163538",
            "c1f687ccb99f1355aabd9139f177bc99283e201e42d3385b4610ab2af5faec1e",
            "7058e369222d6399fffb5672a0adee580b622df0364d89115bb2ea62fa1d5599",
            "d5fb052fd1928be41a2f1895d5de30370686fcfb689b4574f2e2827543989a21",
            "8f18d8fe1805bc137e576e3212a527bb2b056651f5d34ed0ed7bcf02a7a3c485",
            "ebc94e1fdd932771e734241fe4e7d9470ba92e622f7745654ec34c991d1a7d76");
    private static final String CANDIDATES = """
            SELECT id, name, description, content, script_type, supported_os FROM script
            WHERE is_template = TRUE AND is_public = TRUE AND created_by IS NULL AND version = 1
              AND (created_at = updated_at OR (created_at IS NULL AND updated_at IS NULL))
            FOR UPDATE
            """;
    private static final List<String> SNAPSHOTS = List.of(
            "SELECT definition_json FROM workflow_version",
            "SELECT intent_json FROM ai_ops_repair_attempt",
            "SELECT execution_json FROM ai_ops_repair_asset",
            "SELECT provenance_json FROM task WHERE provenance_json IS NOT NULL",
            "SELECT provenance_json FROM dispatch_confirmation WHERE provenance_json IS NOT NULL");
    private static final String DELETE = """
            DELETE FROM script WHERE id = ?
              AND NOT EXISTS (SELECT 1 FROM task WHERE script_id = ?)
              AND NOT EXISTS (SELECT 1 FROM ai_ops_repair_asset WHERE script_id = ?)
            """;

    @Override
    public Integer getChecksum() {
        var crc = new CRC32();
        crc.update((ORIGINALS + CANDIDATES + SNAPSHOTS + DELETE).getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        if (!connection.getAutoCommit()) {
            retire(connection);
            return;
        }
        // MySQL may run Java migrations in auto-commit mode. Hold the candidate locks until deletion.
        connection.setAutoCommit(false);
        try {
            retire(connection);
            connection.commit();
        } catch (Exception failure) {
            connection.rollback();
            throw failure;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static void retire(Connection connection) throws Exception {
        var candidates = new HashSet<Long>();
        var digest = MessageDigest.getInstance("SHA-256");
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(CANDIDATES)) {
            while (rows.next()) {
                if (!"bash".equals(rows.getString("script_type")) || !"".equals(rows.getString("supported_os"))) continue;
                var original = String.join("\0", rows.getString("name"), rows.getString("description"), rows.getString("content"));
                if (ORIGINALS.contains(HexFormat.of().formatHex(digest.digest(original.getBytes(StandardCharsets.UTF_8))))) {
                    candidates.add(rows.getLong("id"));
                }
            }
        }
        if (candidates.isEmpty()) return;
        excludeReferences(connection, candidates);
        try (var delete = connection.prepareStatement(DELETE)) {
            for (long id : candidates) {
                delete.setLong(1, id);
                delete.setLong(2, id);
                delete.setLong(3, id);
                delete.executeUpdate();
            }
        }
    }

    private static void excludeReferences(Connection connection, Set<Long> candidates) throws SQLException {
        var json = new JsonFactory();
        try (var statement = connection.createStatement()) {
            // Stream history with Connector/J instead of buffering every task in the driver.
            if ("MySQL".equals(connection.getMetaData().getDatabaseProductName())) {
                statement.setFetchSize(Integer.MIN_VALUE);
            }
            for (String query : SNAPSHOTS) {
                try (var rows = statement.executeQuery(query)) {
                    while (rows.next()) {
                        try (var parser = json.createParser(rows.getCharacterStream(1))) {
                            if (parser.nextToken() != JsonToken.START_OBJECT) {
                                candidates.clear();
                                return;
                            }
                            while (parser.nextToken() != null) {
                                if (parser.currentToken() != JsonToken.FIELD_NAME) continue;
                                String key = parser.currentName();
                                if (!"scriptId".equals(key) && !"script_id".equals(key)) continue;
                                if (parser.nextToken() != JsonToken.VALUE_NULL) {
                                    candidates.remove(Long.parseLong(parser.getText().trim()));
                                    if (candidates.isEmpty()) return;
                                }
                            }
                        } catch (IOException | NumberFormatException ambiguous) {
                            // A damaged legacy snapshot cannot prove that a script is unused.
                            candidates.clear();
                            return;
                        }
                    }
                }
            }
        }
    }
}
