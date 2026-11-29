ALTER TABLE iot_threshold_rule DROP CONSTRAINT iot_threshold_rule_rule_type_check;
ALTER TABLE iot_threshold_rule ADD CONSTRAINT iot_threshold_rule_rule_type_check CHECK (
    rule_type IN ('metric_threshold','offline','low_battery','low_signal','data_timeout','fault','sensor_stuck','data_anomaly'));

ALTER TABLE iot_alert ADD COLUMN field_id BIGINT REFERENCES field(id) ON DELETE SET NULL;
ALTER TABLE iot_alert ADD COLUMN field_label VARCHAR(200);
ALTER TABLE iot_alert ADD COLUMN closed_at TIMESTAMPTZ;
ALTER TABLE iot_alert ADD COLUMN closed_by VARCHAR(100);
UPDATE iot_alert a SET field_id=d.field_id,field_label=f.name
FROM patrol_device d LEFT JOIN field f ON f.id=d.field_id WHERE d.id=a.device_id;
CREATE UNIQUE INDEX uq_iot_alert_open ON iot_alert(rule_id,device_id) WHERE status IN ('active','acknowledged');
CREATE INDEX idx_iot_alert_field_time ON iot_alert(field_id,triggered_at DESC);

CREATE TABLE iot_alert_rule_state (
    rule_id BIGINT REFERENCES iot_threshold_rule(id) ON DELETE CASCADE,
    device_id BIGINT REFERENCES patrol_device(id) ON DELETE CASCADE,
    condition_since TIMESTAMPTZ,
    sample_at TIMESTAMPTZ,
    sample_value DOUBLE PRECISION,
    sample_count INT NOT NULL DEFAULT 0,
    last_fired_at TIMESTAMPTZ,
    PRIMARY KEY(rule_id,device_id)
);

CREATE TABLE iot_alert_operation (
    id BIGSERIAL PRIMARY KEY,
    alert_id BIGINT NOT NULL REFERENCES iot_alert(id) ON DELETE RESTRICT,
    action VARCHAR(32) NOT NULL,
    actor VARCHAR(100) NOT NULL,
    note TEXT,
    operated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_iot_alert_operation_alert ON iot_alert_operation(alert_id,id);
