CREATE TABLE host_security_script_generation (
    session_id VARCHAR(64) NOT NULL PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    finding_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    first_run_id VARCHAR(64) NOT NULL,
    saved_run_id VARCHAR(64) NULL,
    invocation_id VARCHAR(128) NULL,
    version_id BIGINT NULL,
    version_number INT NULL,
    sha256 CHAR(64) NULL,
    CONSTRAINT uk_hs_generation_first_run UNIQUE (first_run_id),
    CONSTRAINT uk_hs_generation_version UNIQUE (version_id),
    CONSTRAINT fk_hs_generation_finding FOREIGN KEY (finding_id) REFERENCES host_security_finding(id),
    CONSTRAINT fk_hs_generation_version FOREIGN KEY (version_id) REFERENCES host_security_script_version(id),
    CONSTRAINT ck_hs_generation_scope CHECK (generation > 0 AND actor_id > 0 AND kind IN ('VERIFY','REMEDIATE')),
    CONSTRAINT ck_hs_generation_receipt CHECK (
        (saved_run_id IS NULL AND invocation_id IS NULL AND version_id IS NULL AND version_number IS NULL AND sha256 IS NULL)
        OR (saved_run_id IS NOT NULL AND invocation_id IS NOT NULL AND version_id IS NOT NULL
            AND version_number IS NOT NULL AND version_number > 0 AND sha256 IS NOT NULL)
    )
) ENGINE=InnoDB;
