CREATE TABLE agent_session (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    field_id BIGINT REFERENCES field(id) ON DELETE SET NULL,
    strategy_mode VARCHAR(24) NOT NULL DEFAULT 'BALANCED',
    title VARCHAR(160),
    created_by BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE agent_turn (
    id BIGSERIAL PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES agent_session(id) ON DELETE CASCADE,
    field_id BIGINT REFERENCES field(id) ON DELETE SET NULL,
    scenario_key VARCHAR(48) NOT NULL DEFAULT 'live',
    user_message TEXT NOT NULL,
    image_ref TEXT,
    input_modality VARCHAR(16) NOT NULL DEFAULT 'TEXT',
    intent VARCHAR(48) NOT NULL DEFAULT 'FIELD_ADVICE',
    strategy_mode VARCHAR(24) NOT NULL DEFAULT 'BALANCED',
    trace_json JSONB,
    what_if_json JSONB,
    fleet_plan_json JSONB,
    spatial_directive_json JSONB,
    citations_json JSONB,
    answer_markdown TEXT,
    llm_provider VARCHAR(32),
    llm_model VARCHAR(80),
    latency_ms INT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE agent_action_audit (
    id BIGSERIAL PRIMARY KEY,
    turn_id BIGINT REFERENCES agent_turn(id) ON DELETE SET NULL,
    field_id BIGINT REFERENCES field(id) ON DELETE SET NULL,
    scenario_key VARCHAR(48) NOT NULL DEFAULT 'live',
    action_type VARCHAR(40) NOT NULL,
    safety_level VARCHAR(8) NOT NULL DEFAULT 'L2',
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    veto_reason TEXT,
    proposed_payload_json JSONB,
    final_payload_json JSONB,
    expected_gain_yuan_per_mu NUMERIC(10,2),
    expected_water_save_pct NUMERIC(6,2),
    linked_entity_type VARCHAR(40),
    linked_entity_id BIGINT,
    operator_name VARCHAR(80),
    decided_at TIMESTAMPTZ,
    executed_at TIMESTAMPTZ,
    reflection_json JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE agent_field_memory (
    id BIGSERIAL PRIMARY KEY,
    field_id BIGINT NOT NULL REFERENCES field(id) ON DELETE CASCADE,
    memory_type VARCHAR(32) NOT NULL,
    title VARCHAR(120) NOT NULL,
    content TEXT NOT NULL,
    structured_json JSONB,
    source VARCHAR(24) NOT NULL DEFAULT 'EXPLICIT',
    active BOOLEAN NOT NULL DEFAULT true,
    expires_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE agent_watchdog_rule (
    id BIGSERIAL PRIMARY KEY,
    field_id BIGINT REFERENCES field(id) ON DELETE CASCADE,
    name VARCHAR(120) NOT NULL,
    natural_text TEXT NOT NULL,
    condition_json JSONB NOT NULL,
    action_template_json JSONB NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT true,
    cooldown_hours INT NOT NULL DEFAULT 24,
    last_triggered_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE agent_watchdog_event (
    id BIGSERIAL PRIMARY KEY,
    rule_id BIGINT NOT NULL REFERENCES agent_watchdog_rule(id) ON DELETE CASCADE,
    field_id BIGINT NOT NULL REFERENCES field(id) ON DELETE CASCADE,
    scenario_key VARCHAR(48) NOT NULL DEFAULT 'live',
    snapshot_json JSONB,
    action_audit_id BIGINT REFERENCES agent_action_audit(id) ON DELETE SET NULL,
    acknowledged BOOLEAN NOT NULL DEFAULT false,
    triggered_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_agent_session_field_updated ON agent_session(field_id, updated_at DESC);
CREATE INDEX idx_agent_turn_session_id ON agent_turn(session_id, id);
CREATE INDEX idx_agent_turn_field_scenario ON agent_turn(field_id, scenario_key, created_at DESC);
CREATE INDEX idx_agent_action_turn ON agent_action_audit(turn_id);
CREATE INDEX idx_agent_action_field_status ON agent_action_audit(field_id, scenario_key, status, created_at DESC);
CREATE INDEX idx_agent_memory_field_active ON agent_field_memory(field_id, active);
CREATE INDEX idx_agent_watchdog_rule_field ON agent_watchdog_rule(field_id, enabled);
CREATE INDEX idx_agent_watchdog_event_rule ON agent_watchdog_event(rule_id, triggered_at DESC);
CREATE INDEX idx_agent_watchdog_event_field ON agent_watchdog_event(field_id, scenario_key, acknowledged, triggered_at DESC);
CREATE INDEX idx_agent_watchdog_event_action ON agent_watchdog_event(action_audit_id);
