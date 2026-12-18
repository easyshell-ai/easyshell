package db.support;

import java.util.List;

/** Drafts belong to the original transcript. Domain records and submission receipts outlive it. */
public final class BusinessDraftSchema {
    private BusinessDraftSchema() {}

    public static List<String> ddl() {
        return List.of("""
                CREATE TABLE ai_chat_business_draft (
                    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                    draft_id VARCHAR(36) NOT NULL,
                    actor_id BIGINT NOT NULL,
                    submission_digest CHAR(64) NOT NULL,
                    step_key VARCHAR(24) NOT NULL,
                    session_id VARCHAR(64) NOT NULL,
                    turn_id VARCHAR(64) NOT NULL,
                    run_id VARCHAR(64) NOT NULL,
                    user_message_id BIGINT NOT NULL,
                    assistant_message_id BIGINT NULL,
                    version BIGINT NOT NULL DEFAULT 1,
                    fields_json MEDIUMTEXT NOT NULL,
                    targets_json MEDIUMTEXT NOT NULL,
                    stale_targets BOOLEAN NOT NULL DEFAULT FALSE,
                    business_id BIGINT NULL,
                    business_digest CHAR(64) NULL,
                    CONSTRAINT uk_business_draft_id UNIQUE(draft_id),
                    CONSTRAINT uk_business_draft_step UNIQUE(actor_id,submission_digest,step_key),
                    CONSTRAINT uk_business_draft_result UNIQUE(step_key,business_id),
                    CONSTRAINT fk_business_draft_question FOREIGN KEY(user_message_id)
                        REFERENCES ai_chat_message(id) ON DELETE CASCADE,
                    CONSTRAINT fk_business_draft_answer FOREIGN KEY(assistant_message_id)
                        REFERENCES ai_chat_message(id) ON DELETE CASCADE
                )
                """,
                "CREATE INDEX idx_business_draft_run ON ai_chat_business_draft(run_id,session_id,id)");
    }
}
