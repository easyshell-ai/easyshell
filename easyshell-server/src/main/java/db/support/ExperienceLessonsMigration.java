package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Generation claims contain no transcript. Forgetting a summary also forgets its derived text. */
public abstract class ExperienceLessonsMigration extends BaseJavaMigration {
    private static final String SOURCE = """
            CREATE TABLE IF NOT EXISTS ai_experience_source (
                session_id VARCHAR(64) NOT NULL PRIMARY KEY,
                requested_digest VARCHAR(64) NOT NULL,
                state VARCHAR(16) NOT NULL,
                claim_id VARCHAR(36) NULL,
                claimed_at TIMESTAMP(6) NULL,
                source_digest VARCHAR(64) NULL,
                summary_id BIGINT NULL,
                summary_digest VARCHAR(64) NULL,
                context_revision BIGINT NULL,
                compaction_id BIGINT NULL,
                last_message_id BIGINT NULL,
                generated_at TIMESTAMP(6) NULL,
                CONSTRAINT ck_experience_state CHECK (state IN ('RUNNING','READY','RETRY'))
            )
            """;
    private static final String LESSON = """
            CREATE TABLE IF NOT EXISTS ai_experience_lesson (
                summary_id BIGINT NOT NULL,
                source_digest VARCHAR(64) NOT NULL,
                ordinal INT NOT NULL,
                fields_json MEDIUMTEXT NOT NULL,
                PRIMARY KEY (summary_id, source_digest, ordinal),
                CONSTRAINT fk_experience_summary FOREIGN KEY (summary_id)
                    REFERENCES ai_session_summary(id) ON DELETE CASCADE
            )
            """;

    @Override
    public Integer getChecksum() {
        return (SOURCE + LESSON).hashCode();
    }

    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute(SOURCE);
            statement.execute(LESSON);
        }
    }
}
