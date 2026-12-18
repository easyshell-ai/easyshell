package db.support;

import java.util.stream.Stream;

/** Bind human actions and attachment reuse to the admitted messages on both upgrade paths. */
public abstract class AssistantActionMigration extends AssistantSchemaMigration {
    protected AssistantActionMigration() {
        super(Stream.concat(HumanTurnSchema.ddl().stream(), Stream.of("""
                CREATE TABLE ai_chat_scan_action (
                    action_id VARCHAR(64) NOT NULL PRIMARY KEY,
                    actor_id BIGINT NOT NULL,
                    submission_digest CHAR(64) NOT NULL,
                    step_key VARCHAR(64) NOT NULL,
                    session_id VARCHAR(64) NOT NULL,
                    turn_id VARCHAR(64) NOT NULL,
                    message_id BIGINT NOT NULL,
                    input_digest CHAR(64) NOT NULL,
                    targets_json MEDIUMTEXT NOT NULL,
                    investigation_session_id VARCHAR(64) NOT NULL,
                    scan_id BIGINT NULL,
                    start_claimed BOOLEAN NOT NULL DEFAULT FALSE,
                    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    CONSTRAINT uk_chat_scan_step UNIQUE(actor_id,submission_digest,step_key),
                    CONSTRAINT uk_chat_scan_session UNIQUE(investigation_session_id),
                    CONSTRAINT uk_chat_scan_record UNIQUE(scan_id),
                    CONSTRAINT ck_chat_scan_start CHECK(start_claimed=FALSE OR scan_id IS NOT NULL)
                )
                """, "CREATE INDEX idx_chat_scan_turn ON ai_chat_scan_action(session_id,turn_id)",
                "ALTER TABLE ai_chat_attachment ADD COLUMN source_id VARCHAR(36) NULL",
                "CREATE UNIQUE INDEX uk_attachment_reuse ON ai_chat_attachment(source_id,message_id)",
                "CREATE INDEX idx_attachment_library ON ai_chat_attachment(uploader_user_id,source_id,created_at,id)"
        )).toList());
    }
}
