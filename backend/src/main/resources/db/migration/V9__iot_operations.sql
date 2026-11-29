ALTER TABLE iot_telemetry_dedupe
    ADD COLUMN sampled_at TIMESTAMPTZ,
    ADD COLUMN field_id BIGINT REFERENCES field(id) ON DELETE SET NULL,
    ADD COLUMN source VARCHAR(12) CHECK (source IN ('real','simulated')),
    ADD COLUMN reading JSONB;

CREATE INDEX idx_iot_receipt_device_sample ON iot_telemetry_dedupe(device_id,sampled_at DESC,id DESC)
    WHERE sampled_at IS NOT NULL;
CREATE INDEX idx_iot_events_field_time ON iot_device_event(field_id,created_at DESC);
CREATE INDEX idx_patrol_maintenance_open_due ON patrol_device_maintenance(device_id,due_at)
    WHERE status IN ('planned','in_progress');
