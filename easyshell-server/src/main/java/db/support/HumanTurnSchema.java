package db.support;

import java.util.List;

/** Only identities and digests survive the subscription. No message, selection or credential copy. */
public final class HumanTurnSchema {
    private HumanTurnSchema() { }

    public static List<String> ddl() {
        return List.of(
                "CREATE INDEX idx_chat_submission_run ON ai_chat_submission(run_id)",
                """
                CREATE TABLE ai_chat_human_turn (
                    run_id VARCHAR(64) PRIMARY KEY,
                    run_order BIGINT NOT NULL,
                    turn_id VARCHAR(64) NOT NULL,
                    session_id VARCHAR(64) NOT NULL,
                    actor_id BIGINT NOT NULL,
                    submission_digest CHAR(64) NOT NULL,
                    request_digest CHAR(64) NOT NULL,
                    message_id BIGINT NOT NULL,
                    message_digest CHAR(64) NOT NULL,
                    context_revision BIGINT NULL,
                    ops_plan_id BIGINT NULL,
                    CONSTRAINT uk_human_turn_ops_plan UNIQUE(ops_plan_id),
                    CONSTRAINT uk_human_turn_submission UNIQUE(actor_id, submission_digest),
                    CONSTRAINT uk_human_turn_turn UNIQUE(turn_id),
                    CONSTRAINT uk_human_turn_message UNIQUE(message_id)
                )
                """);
    }
}
