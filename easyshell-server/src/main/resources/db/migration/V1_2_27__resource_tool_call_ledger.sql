-- A reservation is committed before scoped dispatch. Interrupted/uncertain calls never re-dispatch.
CREATE TABLE ai_resource_tool_call (
    invocation_id VARCHAR(128) NOT NULL PRIMARY KEY,
    intent_digest VARCHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL,
    result_text MEDIUMTEXT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT ck_resource_tool_call_state CHECK (state IN ('STARTED', 'SUCCEEDED'))
);
