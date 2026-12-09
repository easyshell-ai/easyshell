CREATE TABLE host_facts_run (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    task_id VARCHAR(64) NOT NULL UNIQUE,
    job_id VARCHAR(64) NOT NULL UNIQUE,
    probe_version VARCHAR(16) NOT NULL,
    status VARCHAR(12) NOT NULL,
    reason VARCHAR(64),
    started_at DATETIME(6) NOT NULL,
    deadline_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6),
    CONSTRAINT uq_host_facts_run_identity UNIQUE (id, agent_id, generation),
    CONSTRAINT fk_host_facts_run_job FOREIGN KEY (job_id, task_id, agent_id, generation)
        REFERENCES job (id, task_id, agent_id, target_generation),
    CONSTRAINT ck_host_facts_run_identity CHECK (generation > 0 AND actor_id > 0),
    CONSTRAINT ck_host_facts_run_deadline CHECK (deadline_at > started_at),
    CONSTRAINT ck_host_facts_run_status CHECK (
        (status IN ('PENDING', 'UNKNOWN') AND finished_at IS NULL)
        OR (status IN ('COMPLETED', 'FAILED') AND finished_at IS NOT NULL)
    ),
    INDEX idx_host_facts_run_sweep (status, id),
    INDEX idx_host_facts_run_actor (agent_id, generation, actor_id, id)
) ENGINE=InnoDB;

CREATE TABLE host_facts_section (
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    section_code VARCHAR(16) NOT NULL,
    attempt_run_id BIGINT NOT NULL,
    last_attempt_at DATETIME(6) NOT NULL,
    state VARCHAR(16) NOT NULL,
    reason VARCHAR(64),
    attempt_facts MEDIUMTEXT,
    complete_run_id BIGINT,
    observed_at DATETIME(6),
    complete_facts MEDIUMTEXT,
    PRIMARY KEY (agent_id, generation, section_code),
    CONSTRAINT fk_host_facts_section_attempt FOREIGN KEY (attempt_run_id, agent_id, generation)
        REFERENCES host_facts_run (id, agent_id, generation),
    CONSTRAINT fk_host_facts_section_complete FOREIGN KEY (complete_run_id, agent_id, generation)
        REFERENCES host_facts_run (id, agent_id, generation),
    CONSTRAINT ck_host_facts_section_code CHECK (section_code IN ('OS', 'PACKAGES', 'SERVICES', 'CONTAINERS')),
    CONSTRAINT ck_host_facts_section_state CHECK (state IN ('COMPLETE', 'PARTIAL', 'UNSUPPORTED', 'FAILED', 'UNOBSERVED')),
    CONSTRAINT ck_host_facts_section_complete CHECK (
        (complete_run_id IS NULL AND observed_at IS NULL AND complete_facts IS NULL AND state <> 'COMPLETE')
        OR (complete_run_id IS NOT NULL AND observed_at IS NOT NULL AND complete_facts IS NOT NULL
            AND complete_run_id <= attempt_run_id AND (state <> 'COMPLETE' OR complete_run_id = attempt_run_id))
    )
) ENGINE=InnoDB;
