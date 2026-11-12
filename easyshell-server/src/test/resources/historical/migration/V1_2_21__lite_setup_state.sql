-- The singleton also serializes changes to the set of enabled accounts.
-- Flyway runs before Hibernate creates legacy business tables. An existing
-- sys_user table is deployment history, even if all its users were removed.
-- LiteSetupMigrationCallback conditionally backfills missing session generations
-- after migrations: direct SQL cannot reference an absent legacy sys_user table.
CREATE TABLE lite_setup_state (
    id INT NOT NULL PRIMARY KEY,
    initialized TINYINT NOT NULL
);
INSERT INTO lite_setup_state (id, initialized)
SELECT 1, CASE WHEN COUNT(*) > 0 THEN 1 ELSE 0 END
FROM information_schema.tables
WHERE LOWER(table_name) IN ('sys_user', 'audit_log', 'agent', 'task', 'script', 'system_config')
  AND LOWER(table_schema) = LOWER(SCHEMA());
