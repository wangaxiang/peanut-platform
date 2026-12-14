CREATE INDEX IF NOT EXISTS idx_farm_event_field_date ON farm_event(field_id, event_date DESC);
CREATE INDEX IF NOT EXISTS idx_irrigation_event_task_type ON irrigation_event_log(task_id, event_type);
CREATE INDEX IF NOT EXISTS idx_iot_telemetry_dedupe_sampled ON iot_telemetry_dedupe(sampled_at);
CREATE INDEX IF NOT EXISTS idx_agent_watchdog_rule_enabled_field ON agent_watchdog_rule(enabled, field_id, id);
CREATE INDEX IF NOT EXISTS idx_agent_watchdog_event_ack_field ON agent_watchdog_event(acknowledged, field_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_agent_action_field_status_created ON agent_action_audit(field_id, status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_agent_field_memory_type_updated ON agent_field_memory(field_id, active, memory_type, updated_at DESC);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_constraint WHERE conrelid = 'auth_refresh_session'::regclass
            AND conname = 'auth_refresh_session_user_id_fkey' AND contype = 'f' AND confdeltype = 'c'
    ) THEN
        ALTER TABLE auth_refresh_session DROP CONSTRAINT IF EXISTS auth_refresh_session_user_id_fkey,
            ADD CONSTRAINT auth_refresh_session_user_id_fkey FOREIGN KEY (user_id) REFERENCES sys_user(id) ON DELETE CASCADE;
    END IF;

    IF NOT EXISTS (
        SELECT FROM pg_constraint WHERE conrelid = 'auth_refresh_session'::regclass
            AND conname = 'auth_refresh_session_previous_id_fkey' AND contype = 'f' AND confdeltype = 'n'
    ) THEN
        ALTER TABLE auth_refresh_session DROP CONSTRAINT IF EXISTS auth_refresh_session_previous_id_fkey,
            ADD CONSTRAINT auth_refresh_session_previous_id_fkey FOREIGN KEY (previous_id)
                REFERENCES auth_refresh_session(id) ON DELETE SET NULL;
    END IF;
END;
$$;
