ALTER TABLE prescription_map
    ADD COLUMN IF NOT EXISTS title VARCHAR(160),
    ADD COLUMN IF NOT EXISTS growth_stage VARCHAR(40),
    ADD COLUMN IF NOT EXISTS source_mode VARCHAR(32) NOT NULL DEFAULT 'ndvi_soil',
    ADD COLUMN IF NOT EXISTS grid_size_m INT NOT NULL DEFAULT 15,
    ADD COLUMN IF NOT EXISTS applicator_mode VARCHAR(32) NOT NULL DEFAULT 'drone',
    ADD COLUMN IF NOT EXISTS target_pest_code VARCHAR(64),
    ADD COLUMN IF NOT EXISTS chemical_name VARCHAR(120),
    ADD COLUMN IF NOT EXISTS water_volume_l_per_mu DECIMAL(8,2),
    ADD COLUMN IF NOT EXISTS summary JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS guardrails JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS original_zones JSONB,
    ADD COLUMN IF NOT EXISTS device_id BIGINT REFERENCES patrol_device(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS execution_mode VARCHAR(24),
    ADD COLUMN IF NOT EXISTS execution_progress INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS actual_summary JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS farm_event_id BIGINT REFERENCES farm_event(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS confirmed_by VARCHAR(100),
    ADD COLUMN IF NOT EXISTS executed_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS failure_reason TEXT,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

CREATE INDEX IF NOT EXISTS idx_prescription_field_created ON prescription_map (field_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_prescription_status ON prescription_map (status);

CREATE TABLE IF NOT EXISTS prescription_execution_log (
    id BIGSERIAL PRIMARY KEY,
    prescription_id BIGINT NOT NULL REFERENCES prescription_map(id) ON DELETE CASCADE,
    event_type VARCHAR(40) NOT NULL,
    status_from VARCHAR(24),
    status_to VARCHAR(24),
    actor VARCHAR(100),
    payload JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_prescription_execution_log_created
    ON prescription_execution_log (prescription_id, created_at DESC);

INSERT INTO iot_device_type (code, name, category, default_offline_timeout_seconds, capability_schema, is_system)
VALUES
    ('sprayer_drone', '植保作业无人机', 'applicator', 90,
     '{"prescription_spray":true,"prescription_fertilize":true,"tank_capacity_l":30,"swath_width_m":6}', true),
    ('variable_spreader', '变量施肥施药农机', 'applicator', 180,
     '{"prescription_fertilize":true,"prescription_spray":true,"hopper_capacity_kg":200,"swath_width_m":12}', true)
ON CONFLICT (code) DO NOTHING;
