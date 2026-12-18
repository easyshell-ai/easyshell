package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

/** Extend the original send guards for evidence columns added after the ledger was introduced. */
public abstract class DeliveryReceiptsMigration extends BaseJavaMigration {
    private static final String RESOURCE = "/db/schema/delivery-receipts-v1.sql";
    private static final String H2_GUARD = """
            CREATE TRIGGER trg_send_evidence BEFORE INSERT, UPDATE ON job_send_attempt FOR EACH ROW AS '
            org.h2.api.Trigger create() {
                return new org.h2.tools.TriggerAdapter() {
                    public void fire(java.sql.Connection c, java.sql.ResultSet before, java.sql.ResultSet after)
                            throws java.sql.SQLException {
                        String coverage = after.getString("result_coverage");
                        if (coverage != null && (!"RESULT".equals(after.getString("state"))
                                || !java.util.Set.of("COMPLETE", "TRUNCATED", "MISSING").contains(coverage))) {
                            throw new java.sql.SQLException("SEND_COVERAGE", "45000");
                        }
                        if (before != null && "RESULT".equals(before.getString("state"))
                                && (!java.util.Objects.equals(before.getString("result_coverage"), coverage)
                                || !java.util.Objects.equals(before.getString("result_payload"), after.getString("result_payload")))) {
                            throw new java.sql.SQLException("SEND_TERMINAL", "45000");
                        }
                    }
                };
            }'
            """;
    private static final String MYSQL_INSERT = """
            CREATE TRIGGER trg_send_evidence_insert BEFORE INSERT ON job_send_attempt FOR EACH ROW
            BEGIN
                IF NEW.result_coverage IS NOT NULL THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='SEND_COVERAGE';
                END IF;
            END
            """;
    private static final String MYSQL_UPDATE = """
            CREATE TRIGGER trg_send_evidence_update BEFORE UPDATE ON job_send_attempt FOR EACH ROW
            BEGIN
                IF NEW.result_coverage IS NOT NULL AND (CAST(NEW.state AS BINARY) <> CAST('RESULT' AS BINARY)
                        OR CAST(NEW.result_coverage AS BINARY) NOT IN (
                            CAST('COMPLETE' AS BINARY), CAST('TRUNCATED' AS BINARY), CAST('MISSING' AS BINARY))) THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='SEND_COVERAGE';
                END IF;
                IF OLD.state = 'RESULT' AND (
                        NOT (CAST(OLD.result_coverage AS BINARY) <=> CAST(NEW.result_coverage AS BINARY))
                        OR NOT (CAST(OLD.result_payload AS BINARY) <=> CAST(NEW.result_payload AS BINARY))) THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='SEND_TERMINAL';
                END IF;
            END
            """;

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        try (var input = DeliveryReceiptsMigration.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IOException("Missing schema resource: " + RESOURCE);
            crc.update(input.readAllBytes());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot checksum delivery receipts", failure);
        }
        for (String ddl : List.of(H2_GUARD, MYSQL_INSERT, MYSQL_UPDATE)) {
            crc.update(ddl.getBytes(StandardCharsets.UTF_8));
        }
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException, IOException {
        var connection = context.getConnection();
        var guards = switch (connection.getMetaData().getDatabaseProductName()) {
            case "H2" -> List.of(H2_GUARD);
            case "MySQL" -> List.of(MYSQL_INSERT, MYSQL_UPDATE);
            default -> throw new SQLException("SEND_DIALECT", "45000");
        };
        FinalSchemaInstaller.executeResource(connection, RESOURCE);
        try (var statement = connection.createStatement()) {
            for (String guard : guards) statement.execute(guard);
        }
    }
}
