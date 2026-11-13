ALTER TABLE agent ADD COLUMN reported_ip VARCHAR(64);
ALTER TABLE agent ADD COLUMN connection_ip VARCHAR(64);
ALTER TABLE agent ADD COLUMN ip_source VARCHAR(32);
UPDATE agent SET reported_ip=ip, ip_source='legacy' WHERE reported_ip IS NULL;
CREATE TABLE host_registration_detection (
 install_id VARCHAR(36) NOT NULL PRIMARY KEY,
 agent_id VARCHAR(64) NOT NULL,
 actor_id BIGINT NOT NULL,
 task_id VARCHAR(64) NOT NULL,
 parsed_at DATETIME(6),
 created_at DATETIME(6) NOT NULL
) ENGINE=InnoDB;
