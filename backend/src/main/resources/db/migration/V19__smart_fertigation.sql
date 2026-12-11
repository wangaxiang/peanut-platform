ALTER TABLE irrigation_device
    ADD COLUMN IF NOT EXISTS access_mode VARCHAR(20) NOT NULL DEFAULT 'real' CHECK (access_mode IN ('real','simulated')),
    ADD COLUMN IF NOT EXISTS zone_names JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS max_flow_lmin DECIMAL(8,2) NOT NULL DEFAULT 60.0,
    ADD COLUMN IF NOT EXISTS current_phase VARCHAR(24) NOT NULL DEFAULT 'idle',
    ADD COLUMN IF NOT EXISTS valve_states JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS last_status JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS mqtt_secret_hash VARCHAR(100),
    ADD COLUMN IF NOT EXISTS remark TEXT,
    ADD COLUMN IF NOT EXISTS retired_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

CREATE INDEX IF NOT EXISTS idx_irrigation_device_field_status ON irrigation_device(field_id, status);
CREATE INDEX IF NOT EXISTS idx_irrigation_device_online ON irrigation_device(online, last_seen_at);

ALTER TABLE irrigation_task
    ADD COLUMN IF NOT EXISTS prescription_id BIGINT REFERENCES prescription_map(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS farm_event_id BIGINT REFERENCES farm_event(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS mode VARCHAR(20) NOT NULL DEFAULT 'water_only',
    ADD COLUMN IF NOT EXISTS stage_phase VARCHAR(24) NOT NULL DEFAULT 'pending',
    ADD COLUMN IF NOT EXISTS progress_pct INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS guardrails JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS actual_fertilizer JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS operator VARCHAR(100),
    ADD COLUMN IF NOT EXISTS remark TEXT,
    ADD COLUMN IF NOT EXISTS failure_reason TEXT,
    ADD COLUMN IF NOT EXISTS is_simulated BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX IF NOT EXISTS idx_irrigation_task_field_created ON irrigation_task(field_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_irrigation_task_device_status ON irrigation_task(device_id, status);

ALTER TABLE field
    ADD COLUMN IF NOT EXISTS auto_irrigation_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS auto_irrigation_rain_skip BOOLEAN NOT NULL DEFAULT TRUE;

CREATE TABLE IF NOT EXISTS irrigation_event_log (
    id BIGSERIAL PRIMARY KEY,
    field_id BIGINT REFERENCES field(id) ON DELETE CASCADE,
    device_id BIGINT REFERENCES irrigation_device(id) ON DELETE SET NULL,
    task_id BIGINT REFERENCES irrigation_task(id) ON DELETE SET NULL,
    event_type VARCHAR(40) NOT NULL,
    summary VARCHAR(240) NOT NULL,
    payload JSONB NOT NULL DEFAULT '{}'::jsonb,
    actor VARCHAR(100),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_irrigation_event_field_created ON irrigation_event_log(field_id, created_at DESC);
