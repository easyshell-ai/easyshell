-- Offline development-conversion fixture only. Not in either production Flyway location.
-- IDs and serialized evidence are retained; never import these records as executable requests.
CREATE TABLE legacy_team_archive (
    source_table VARCHAR(64) NOT NULL,
    source_id VARCHAR(160) NOT NULL,
    session_id VARCHAR(64) NULL,
    schema_version INTEGER NOT NULL,
    payload_json LONGTEXT NOT NULL,
    payload_sha256 CHAR(64) NOT NULL,
    PRIMARY KEY(source_table,source_id),
    CONSTRAINT ck_legacy_team_archive_version CHECK(schema_version=1)
);
INSERT INTO legacy_team_archive VALUES('ai_team_call','unknown-call','old-group',1,'{"status":"UNKNOWN","usage_status":"UNKNOWN","call_id":"unknown-call"}','9280dcc15ce17ca89c18c59b3c9203b2eaa47fd543b650106bbeff26dec33008');
