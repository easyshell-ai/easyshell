package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Only the decision transaction can attest which rule was approved. */
public abstract class CollectorReceiptMigration extends BaseJavaMigration {
    private static final String DDL =
            "ALTER TABLE dispatch_confirmation ADD COLUMN approved_collector_rule_id BIGINT NULL";

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        crc.update(DDL.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        if (!JdbcSchemaSupport.columnExists(connection, "dispatch_confirmation", "approved_collector_rule_id")) {
            try (var statement = connection.createStatement()) {
                statement.execute(DDL);
            }
        }
        if (!FinalSchemaContract.hasCollectorReceipt(connection)) {
            throw new SQLException("Invalid dispatch_confirmation.approved_collector_rule_id");
        }
    }
}
