ALTER TABLE iot_threshold_rule
    ADD COLUMN source_scope VARCHAR(12) NOT NULL DEFAULT 'real',
    ADD CONSTRAINT ck_iot_threshold_rule_source_scope CHECK (source_scope IN ('real', 'simulated'));

UPDATE iot_threshold_rule r
SET source_scope = 'simulated'
FROM patrol_device d
WHERE r.scope_type = 'device' AND r.device_id = d.id AND d.access_mode = 'simulated';
