ALTER TABLE agent_autonomy_policy
    ADD COLUMN IF NOT EXISTS morning_patrol_time VARCHAR(5) NOT NULL DEFAULT '06:30'
        CHECK (morning_patrol_time ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'),
    ADD COLUMN IF NOT EXISTS evening_wrap_time VARCHAR(5) NOT NULL DEFAULT '20:30'
        CHECK (evening_wrap_time ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'),
    ADD COLUMN IF NOT EXISTS event_cooldown_hours INTEGER NOT NULL DEFAULT 2
        CHECK (event_cooldown_hours BETWEEN 1 AND 24),
    ADD COLUMN IF NOT EXISTS quiet_hours_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS quiet_hours_start VARCHAR(5) NOT NULL DEFAULT '22:00'
        CHECK (quiet_hours_start ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'),
    ADD COLUMN IF NOT EXISTS quiet_hours_end VARCHAR(5) NOT NULL DEFAULT '06:00'
        CHECK (quiet_hours_end ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$');
