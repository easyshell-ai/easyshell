package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.zip.CRC32;

/** The original transcript cannot be recovered from an old request digest. */
public abstract class ChatReviewForkMigration extends BaseJavaMigration {
    private static final String DDL =
            "ALTER TABLE ai_chat_submission ADD COLUMN review_from_session_id VARCHAR(64) NULL";

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        crc.update(DDL.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        try (var statement = connection.createStatement()) {
            if (!JdbcSchemaSupport.columnExists(connection, "ai_chat_submission", "review_from_session_id")) {
                statement.execute(DDL);
            }
            try (var rows = statement.executeQuery("SELECT review_from_session_id FROM ai_chat_submission WHERE 1=0")) {
                var meta = rows.getMetaData();
                if (meta.getColumnType(1) != Types.VARCHAR || meta.getPrecision(1) != 64
                        || meta.isNullable(1) != ResultSetMetaData.columnNullable) {
                    throw new SQLException("Invalid ai_chat_submission.review_from_session_id");
                }
            }
        }
    }
}
