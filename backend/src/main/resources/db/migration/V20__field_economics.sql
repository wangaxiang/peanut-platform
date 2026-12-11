CREATE TABLE IF NOT EXISTS field_economics_profile (
    field_id BIGINT PRIMARY KEY REFERENCES field(id) ON DELETE CASCADE,
    water_yuan_per_m3 NUMERIC(8,2) NOT NULL DEFAULT 1.20,
    fertilizer_yuan_per_kg_pure NUMERIC(8,2) NOT NULL DEFAULT 7.50,
    pesticide_yuan_per_mu NUMERIC(8,2) NOT NULL DEFAULT 32.00,
    base_farming_yuan_per_mu NUMERIC(8,2) NOT NULL DEFAULT 360.00,
    target_yield_kg_per_mu NUMERIC(8,2) NOT NULL DEFAULT 350.00,
    peanut_price_yuan_per_kg NUMERIC(8,2) NOT NULL DEFAULT 8.60,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
