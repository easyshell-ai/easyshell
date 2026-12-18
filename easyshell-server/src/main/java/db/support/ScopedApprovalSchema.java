package db.support;

import java.util.List;

/** Approval is personal to the operator of a transcript, and bound to the exact scan when present. */
public final class ScopedApprovalSchema {
    private ScopedApprovalSchema() {}

    public static List<String> ddl() {
        return List.of("""
                CREATE TABLE ai_session_approval (
                    session_id VARCHAR(64) NOT NULL,
                    actor_id BIGINT NOT NULL,
                    scan_id BIGINT NULL,
                    approval_mode VARCHAR(16) NOT NULL,
                    allow_low BOOLEAN NOT NULL,
                    allow_medium BOOLEAN NOT NULL,
                    allow_high BOOLEAN NOT NULL,
                    version BIGINT NOT NULL,
                    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    PRIMARY KEY(session_id,actor_id),
                    CONSTRAINT fk_session_approval_chat FOREIGN KEY(session_id)
                        REFERENCES ai_chat_session(id) ON DELETE CASCADE,
                    CONSTRAINT fk_session_approval_actor FOREIGN KEY(actor_id)
                        REFERENCES sys_user(id) ON DELETE CASCADE,
                    CONSTRAINT ck_session_approval_mode CHECK(approval_mode IN ('OFF','FRONTEND','BACKEND')),
                    CONSTRAINT ck_session_approval_version CHECK(version>0)
                )
                """, """
                UPDATE system_config SET config_value='{"mode":"OFF","levels":[]}'
                WHERE config_key LIKE 'ai.auto-approve.user.%'
                """);
    }
}
