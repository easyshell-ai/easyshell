CREATE TABLE host_tag_suggestion_proposal (
    id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    proposal_json TEXT NOT NULL,
    INDEX idx_tag_suggestion_proposal_expiry (expires_at, id)
) ENGINE=InnoDB;

-- Receipts outlive proposals. These ids record the original confirmation, even
-- after the proposal, actor, host or tag is deleted.
CREATE TABLE host_tag_suggestion_application (
    id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    proposal_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_id BIGINT NOT NULL,
    selection_digest VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    INDEX idx_tag_suggestion_application_expiry (expires_at, id)
) ENGINE=InnoDB;

CREATE TABLE host_tag_suggestion_application_item (
    id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    application_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    candidate_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    hostname VARCHAR(128),
    tag_name VARCHAR(64) NOT NULL,
    tag_id BIGINT,
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin,
    retryable BOOLEAN NOT NULL DEFAULT FALSE,
    attempts INT NOT NULL DEFAULT 0,
    CONSTRAINT fk_tag_suggestion_application_item FOREIGN KEY (application_id)
        REFERENCES host_tag_suggestion_application (id) ON DELETE CASCADE,
    CONSTRAINT uq_tag_suggestion_application_item UNIQUE (application_id, candidate_id, agent_id),
    CONSTRAINT ck_tag_suggestion_application_item CHECK (
        generation > 0 AND (
            (status = 'PENDING' AND tag_id IS NULL AND reason IS NULL AND NOT retryable AND attempts = 0)
            OR (status IN ('APPLIED','ALREADY_PRESENT') AND tag_id IS NOT NULL AND reason IS NULL
                AND NOT retryable AND attempts > 0)
            OR (status = 'FAILED' AND tag_id IS NULL AND reason IS NOT NULL AND attempts > 0)
        )
    )
) ENGINE=InnoDB;
