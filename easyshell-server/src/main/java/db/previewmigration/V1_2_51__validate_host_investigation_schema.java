package db.previewmigration;

import db.support.JdbcSchemaSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

/** Forward validation for databases that already applied Java migrations without checksums. */
public class V1_2_51__validate_host_investigation_schema extends BaseJavaMigration {
    private static final List<String> REQUIRED_COLUMNS = List.of(
            "agent.last_heartbeat_epoch_ms", "agent.registered_epoch_ms", "host_security_scan.ai_summary",
            "host_security_edit.id", "host_security_edit.scan_id", "host_security_edit.finding_id",
            "host_security_edit.actor_user_id", "host_security_edit.session_id", "host_security_edit.tool_call_id",
            "host_security_edit.edit_kind", "host_security_edit.previous_version", "host_security_edit.current_version",
            "host_security_edit.reason", "host_security_edit.before_json", "host_security_edit.after_json",
            "host_security_edit.created_epoch_ms");
    private static final List<String> REQUIRED_INDEXES = List.of(
            "agent.idx_agent_status_heartbeat_epoch", "host_security_edit.idx_hs_edit_scan",
            "host_security_edit.idx_hs_edit_finding");

    @Override public Integer getChecksum() {
        var checksum = new CRC32();
        var contract = "columns:\n" + String.join("\n", REQUIRED_COLUMNS)
                + "\nindexes:\n" + String.join("\n", REQUIRED_INDEXES) + "\nmatching:exact";
        checksum.update(contract.getBytes(StandardCharsets.UTF_8));
        return (int) checksum.getValue();
    }

    @Override public void migrate(Context context) throws SQLException {
        Connection connection = context.getConnection();
        for (String column : REQUIRED_COLUMNS) {
            int separator = column.indexOf('.');
            if (!hasColumn(connection, column.substring(0, separator), column.substring(separator + 1))) {
                throw new SQLException("HOST_INVESTIGATION_SCHEMA_MISSING_COLUMN: " + column);
            }
        }
        for (String index : REQUIRED_INDEXES) {
            int separator = index.indexOf('.');
            if (!JdbcSchemaSupport.indexExists(connection, index.substring(0, separator), index.substring(separator + 1))) {
                throw new SQLException("HOST_INVESTIGATION_SCHEMA_MISSING_INDEX: " + index);
            }
        }
    }

    private boolean hasColumn(Connection connection, String table, String column) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT 1 FROM information_schema.columns "
                + "WHERE table_schema=SCHEMA() AND LOWER(table_name)=? AND LOWER(column_name)=?")) {
            statement.setString(1, table);
            statement.setString(2, column);
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }
}
