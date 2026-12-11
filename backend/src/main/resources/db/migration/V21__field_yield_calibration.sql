CREATE TABLE IF NOT EXISTS field_yield_calibration (
    id BIGSERIAL PRIMARY KEY,
    field_id BIGINT NOT NULL REFERENCES field(id) ON DELETE CASCADE,
    harvest_date DATE NOT NULL,
    actual_yield_kg_per_mu NUMERIC(8,2) NOT NULL CHECK (actual_yield_kg_per_mu > 0),
    predicted_yield_kg_per_mu NUMERIC(8,2) NOT NULL CHECK (predicted_yield_kg_per_mu > 0),
    error_pct NUMERIC(6,2) NOT NULL,
    notes VARCHAR(240),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_field_yield_cal_field_date
    ON field_yield_calibration (field_id, harvest_date DESC, id DESC);
