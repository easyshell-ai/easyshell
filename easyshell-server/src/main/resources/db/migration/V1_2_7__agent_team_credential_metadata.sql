-- Non-secret identity/version metadata only. Never infer a version from existing keys.
CREATE TABLE ai_team_credential_metadata (
    config_key varchar(128) NOT NULL PRIMARY KEY,
    credential_ref varchar(36) NOT NULL,
    credential_version varchar(36) NULL,
    CONSTRAINT uk_team_credential_ref UNIQUE (credential_ref),
    CONSTRAINT ck_team_credential_ref_uuid CHECK (CHAR_LENGTH(credential_ref)=36 AND
        REGEXP_LIKE(credential_ref,'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$','c')),
    CONSTRAINT ck_team_credential_version_uuid CHECK (credential_version IS NULL OR
        (CHAR_LENGTH(credential_version)=36 AND REGEXP_LIKE(credential_version,'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$','c'))),
    -- Exact ASCII allowlist, independent of collation/PAD SPACE in both supported dialects.
    CONSTRAINT ck_team_credential_key CHECK (
        CHAR_LENGTH(config_key)=17
        AND ASCII(SUBSTRING(config_key,1,1))=97 AND ASCII(SUBSTRING(config_key,2,1))=105
        AND ASCII(SUBSTRING(config_key,3,1))=46 AND ASCII(SUBSTRING(config_key,4,1))=111
        AND ASCII(SUBSTRING(config_key,5,1))=112 AND ASCII(SUBSTRING(config_key,6,1))=101
        AND ASCII(SUBSTRING(config_key,7,1))=110 AND ASCII(SUBSTRING(config_key,8,1))=97
        AND ASCII(SUBSTRING(config_key,9,1))=105 AND ASCII(SUBSTRING(config_key,10,1))=46
        AND ASCII(SUBSTRING(config_key,11,1))=97 AND ASCII(SUBSTRING(config_key,12,1))=112
        AND ASCII(SUBSTRING(config_key,13,1))=105 AND ASCII(SUBSTRING(config_key,14,1))=45
        AND ASCII(SUBSTRING(config_key,15,1))=107 AND ASCII(SUBSTRING(config_key,16,1))=101
        AND ASCII(SUBSTRING(config_key,17,1))=121
    )
) ENGINE=InnoDB;
