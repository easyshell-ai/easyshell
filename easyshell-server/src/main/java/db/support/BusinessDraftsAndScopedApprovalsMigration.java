package db.support;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/** Retire pre-scope approvals once, before any application recovery work can run. */
public abstract class BusinessDraftsAndScopedApprovalsMigration extends BaseJavaMigration {
    private static final List<String> DDL = Stream.of(BusinessDraftSchema.ddl(), ScopedApprovalSchema.ddl(),
            PlanSubmissionSchema.ddl(), ScopedConsentSchema.ddl()).flatMap(List::stream).toList();
    private static final String PLANS = """
            SELECT id, definition_json FROM ai_ops_plan
            WHERE id >= ? AND approval_revision = 0 ORDER BY id LIMIT 128 FOR UPDATE
            """;
    private static final String CLOSE = """
            UPDATE ai_ops_plan SET definition_json = ?, approval_revision = approval_revision + 1
            WHERE id = ? AND approval_revision = 0
            """;
    private static final String LEVELS = "autoApproveLevels";
    private static final JsonFactory JSON = new JsonFactory();

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        crc.update(String.join("\n", DDL).getBytes(StandardCharsets.UTF_8));
        crc.update((PLANS + CLOSE + LEVELS + ":[];retireLegacy:v1").getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        try (var statement = connection.createStatement()) {
            for (String sql : DDL) statement.execute(sql);
        }
        ScopedConsentSchema.retireLegacy(connection);
        closePlanApprovals(connection);
    }

    private static void closePlanApprovals(Connection connection) throws SQLException {
        // Fence every old editor, including for already-off and soft-deleted plans. The plan and
        // wake versions identify scheduled work and must not change with an approval decision.
        // MySQL can run a Java migration in auto-commit mode. Keep each page locked through its update.
        boolean ownTransaction = connection.getAutoCommit();
        if (ownTransaction) connection.setAutoCommit(false);
        try (var plans = connection.prepareStatement(PLANS); var close = connection.prepareStatement(CLOSE)) {
            long cursor = Long.MIN_VALUE;
            while (true) {
                plans.setLong(1, cursor);
                try (var rows = plans.executeQuery()) {
                    if (!rows.next()) return;
                    do {
                        cursor = rows.getLong(1);
                        close.setString(1, withoutApprovals(cursor, rows.getString(2)));
                        close.setLong(2, cursor);
                        close.addBatch();
                    } while (rows.next());
                }
                for (int updated : close.executeBatch()) {
                    if (updated != 1 && updated != Statement.SUCCESS_NO_INFO) {
                        throw new SQLException("Plan changed during approval cutover");
                    }
                }
                if (ownTransaction) connection.commit();
            }
        } catch (SQLException | RuntimeException failure) {
            if (ownTransaction) connection.rollback();
            throw failure;
        } finally {
            if (ownTransaction) connection.setAutoCommit(true);
        }
    }

    // Replace only the root property value. Round-tripping through a plan DTO or a JSON tree
    // would lose unknown fields or change the precision of unrelated numbers.
    private static String withoutApprovals(long id, String definition) throws SQLException {
        try (var parser = JSON.createParser(definition)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IOException("Expected plan object");
            var result = new StringBuilder();
            int offset = 0;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                boolean approvals = LEVELS.equals(parser.currentName());
                parser.nextToken();
                if (approvals) {
                    result.append(definition, offset, (int) parser.currentTokenLocation().getCharOffset()).append("[]");
                    parser.skipChildren();
                    parser.finishToken();
                    offset = (int) parser.currentLocation().getCharOffset();
                } else {
                    parser.skipChildren();
                }
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) {
                throw new IOException("Expected one complete plan object");
            }
            return offset == 0 ? definition : result.append(definition, offset, definition.length()).toString();
        } catch (IOException invalid) {
            throw new SQLException("Cannot close automatic approvals for ai_ops_plan id=" + id, invalid);
        }
    }
}
