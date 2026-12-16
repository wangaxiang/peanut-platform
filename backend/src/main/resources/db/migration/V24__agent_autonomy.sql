CREATE TABLE IF NOT EXISTS agent_autonomy_policy (
    field_id BIGINT PRIMARY KEY REFERENCES field(id) ON DELETE CASCADE,
    mode VARCHAR(24) NOT NULL DEFAULT 'SEMI_AUTO' CHECK (mode IN ('ADVISORY','SEMI_AUTO','GUARDED_AUTO')),
    morning_patrol_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    event_trigger_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    auto_reflection_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    evening_wrap_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    max_auto_water_m3_per_mu NUMERIC(6,2) NOT NULL DEFAULT 0.25 CHECK (max_auto_water_m3_per_mu BETWEEN 0.05 AND 1.00),
    max_daily_auto_budget_yuan NUMERIC(10,2) NOT NULL DEFAULT 500.00 CHECK (max_daily_auto_budget_yuan BETWEEN 50 AND 50000),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS agent_daily_run (
    id BIGSERIAL PRIMARY KEY,
    field_id BIGINT REFERENCES field(id) ON DELETE CASCADE,
    run_type VARCHAR(32) NOT NULL CHECK (run_type IN ('MORNING_PATROL','EVENT_RESPONSE','AUTO_REFLECTION','EVENING_WRAP','SIMULATED_DAY')),
    scenario_key VARCHAR(64) NOT NULL DEFAULT 'live',
    autonomy_mode VARCHAR(24) NOT NULL CHECK (autonomy_mode IN ('ADVISORY','SEMI_AUTO','GUARDED_AUTO')),
    status VARCHAR(24) NOT NULL CHECK (status IN ('COMPLETED','ACTION_STAGED','AUTO_EXECUTED','VETOED','NO_ACTION')),
    headline VARCHAR(180) NOT NULL,
    summary TEXT NOT NULL,
    metrics_json JSONB,
    action_audit_id BIGINT REFERENCES agent_action_audit(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_agent_daily_run_field_created ON agent_daily_run(field_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_agent_daily_run_type_scene ON agent_daily_run(field_id, run_type, scenario_key, created_at DESC);
