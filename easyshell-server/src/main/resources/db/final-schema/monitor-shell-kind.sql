ALTER TABLE monitor_probe DROP CONSTRAINT ck_monitor_probe_kind;
ALTER TABLE monitor_probe ADD CONSTRAINT ck_monitor_probe_kind
    CHECK (kind IN ('PING','TCP','HTTP','BANDWIDTH','SHELL'));
