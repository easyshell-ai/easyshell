package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

public abstract class ChatHistoryIndexesMigration extends BaseJavaMigration {
    private record Index(String table, String name, List<String> columns) {
        String ddl() {
            return "CREATE INDEX " + name + " ON " + table + "(" + String.join(",", columns) + ")";
        }

        boolean present(Connection connection) throws SQLException {
            return FinalSchemaContract.hasIndex(connection, table, null, false, columns);
        }
    }

    private static final List<Index> INDEXES = List.of(
            new Index("ai_chat_message", "idx_chat_message_history", List.of("session_id", "created_at", "id")),
            new Index("ai_chat_run_snapshot", "idx_chat_run_message",
                    List.of("session_id", "assistant_message_id", "finished")),
            new Index("ai_chat_run_snapshot", "idx_chat_run_latest",
                    List.of("session_id", "finished", "created_at", "run_order")));

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        for (var index : INDEXES) crc.update(index.ddl().getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        try (var statement = connection.createStatement()) {
            for (var index : INDEXES) {
                // MySQL may have committed part of the DDL before the history row was written.
                if (index.present(connection)) continue;
                statement.execute(index.ddl());
                if (!index.present(connection)) throw new SQLException("Invalid chat history index: " + index.name());
            }
        }
    }

    static void verify(Connection connection, List<String> failures) throws SQLException {
        for (var index : INDEXES) {
            if (!index.present(connection)) failures.add("MISSING_INDEX:" + index.table() + "." + index.name());
        }
    }
}
