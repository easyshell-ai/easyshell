-- Server-owned attribution written in the transaction that accepts an existing scoped task.
-- No backfill: presentation history cannot establish this binding.
CREATE TABLE host_security_dispatch_evidence (
    invocation_id VARCHAR(128) NOT NULL PRIMARY KEY,
    scan_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    pending_confirmation BOOLEAN NOT NULL,
    CONSTRAINT uk_hs_dispatch_task UNIQUE (task_id),
    CONSTRAINT fk_hs_dispatch_scan FOREIGN KEY (scan_id) REFERENCES host_security_scan(id),
    CONSTRAINT fk_hs_dispatch_invocation FOREIGN KEY (invocation_id) REFERENCES ai_resource_tool_call(invocation_id)
);
CREATE INDEX idx_hs_dispatch_scan ON host_security_dispatch_evidence (scan_id, run_id);
