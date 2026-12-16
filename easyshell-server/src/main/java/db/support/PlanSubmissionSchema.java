package db.support;

import java.util.List;

public final class PlanSubmissionSchema {
    private PlanSubmissionSchema() {}

    public static List<String> ddl() {
        return List.of(
                "ALTER TABLE ai_ops_plan ADD COLUMN approval_revision BIGINT NOT NULL DEFAULT 0",
                """
                CREATE TABLE ai_ops_plan_submission (
                    actor_id BIGINT NOT NULL,
                    key_digest CHAR(64) NOT NULL,
                    request_digest CHAR(64) NOT NULL,
                    plan_id BIGINT NULL,
                    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    PRIMARY KEY (actor_id, key_digest),
                    CONSTRAINT uk_ai_ops_plan_submission_plan UNIQUE (plan_id)
                )
                """);
    }
}
