package db.support;

import com.easyshell.server.common.time.StorageTime;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

/** Old inquiries have no reliable proposal identity. Leave them unbound. */
public abstract class ChatEvidenceMigration extends BaseJavaMigration {
    private static final List<String> DDL = List.of(
            "ALTER TABLE ai_chat_session ADD COLUMN review_incident_ref VARCHAR(32) NULL",
            "ALTER TABLE ai_ops_inquiry ADD COLUMN task_id VARCHAR(64) NULL",
            "ALTER TABLE ai_ops_inquiry ADD COLUMN proposal_id VARCHAR(64) NULL",
            "ALTER TABLE ai_ops_inquiry ADD COLUMN proposal_version INT NULL",
            "ALTER TABLE ai_ops_inquiry ADD COLUMN wait_id VARCHAR(64) NULL",
            "ALTER TABLE ai_ops_inquiry ADD COLUMN wait_version BIGINT NULL",
            "CREATE INDEX idx_ops_inquiry_proposal ON ai_ops_inquiry(proposal_id,proposal_version,user_id,id)",
            "CREATE INDEX idx_subagent_notif_queue_item ON ai_chat_subagent_notification(queue_item_id)",
            """
            CREATE TABLE ai_chat_evidence_ref (
                id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                session_id VARCHAR(64) NOT NULL,
                run_id VARCHAR(64) NOT NULL,
                turn_id VARCHAR(64) NULL,
                user_id BIGINT NOT NULL,
                message_id BIGINT NULL,
                kind VARCHAR(16) NOT NULL,
                card_json MEDIUMTEXT NOT NULL,
                answer_final BOOLEAN NOT NULL DEFAULT FALSE,
                created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                CONSTRAINT fk_chat_evidence_message FOREIGN KEY(message_id)
                    REFERENCES ai_chat_message(id) ON DELETE CASCADE
            )
            """,
            "CREATE INDEX idx_chat_evidence_run ON ai_chat_evidence_ref(run_id,session_id,id)",
            "CREATE INDEX idx_chat_evidence_message ON ai_chat_evidence_ref(message_id,kind,id)",
            "ALTER TABLE monitor_probe ADD COLUMN raw_run_pruned_from TIMESTAMP(6) NULL",
            "ALTER TABLE monitor_probe ADD COLUMN raw_run_pruned_through TIMESTAMP(6) NULL",
            "ALTER TABLE monitor_probe ADD COLUMN raw_metric_pruned_from TIMESTAMP(6) NULL",
            "ALTER TABLE monitor_probe ADD COLUMN raw_metric_pruned_through TIMESTAMP(6) NULL"
    );
    private static final String LEGACY_HISTORY = """
            UPDATE monitor_probe SET raw_run_pruned_from=created_at,raw_run_pruned_through=?,
                raw_metric_pruned_from=created_at,raw_metric_pruned_through=?
            """;

    @Override
    public Integer getChecksum() {
        var crc = new CRC32();
        crc.update(String.join("\n", DDL).getBytes(StandardCharsets.UTF_8));
        crc.update(LEGACY_HISTORY.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }

    @Override
    public void migrate(Context context) throws SQLException {
        try (var statement = context.getConnection().createStatement()) {
            for (String sql : DDL) statement.execute(sql);
            // Earlier cleanups left no durable proof, even for disabled retention or a zero count.
            // Use the database instant in the monitor storage offset, independent of the Flyway JVM zone.
            try (var clock = statement.executeQuery("SELECT CURRENT_TIMESTAMP(6)");
                 var seed = context.getConnection().prepareStatement(LEGACY_HISTORY)) {
                if (!clock.next()) throw new SQLException("Missing monitor history upgrade clock");
                var through = StorageTime.encode(clock.getTimestamp(1).toInstant());
                seed.setObject(1, through);
                seed.setObject(2, through);
                seed.executeUpdate();
            }
        }
    }
}
