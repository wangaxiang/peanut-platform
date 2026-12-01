ALTER TABLE field
    ADD COLUMN field_capacity_vwc NUMERIC(5,2) DEFAULT 30.00 CHECK (field_capacity_vwc BETWEEN 10 AND 60),
    ADD COLUMN variety_cycle_days INTEGER NOT NULL DEFAULT 125 CHECK (variety_cycle_days BETWEEN 90 AND 365),
    ADD COLUMN calibrated_growth_stage VARCHAR(30) CHECK (calibrated_growth_stage IN ('苗期','花针期','结荚期','饱果期','收获期')),
    ADD COLUMN calibrated_stage_at DATE,
    ADD CONSTRAINT chk_field_stage_calibration_pair
        CHECK ((calibrated_growth_stage IS NULL) = (calibrated_stage_at IS NULL));

CREATE TABLE sys_user (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(80) NOT NULL UNIQUE,
    password_hash VARCHAR(60) NOT NULL,
    role VARCHAR(16) NOT NULL CHECK (role IN ('ADMIN','OPERATOR','VIEWER')),
    field_ids BIGINT[] NOT NULL DEFAULT '{}',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE auth_refresh_session (
    id UUID PRIMARY KEY,
    family_id UUID NOT NULL,
    user_id BIGINT NOT NULL REFERENCES sys_user(id),
    token_hash CHAR(64) NOT NULL UNIQUE,
    previous_id UUID UNIQUE REFERENCES auth_refresh_session(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    rotated_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ
);
CREATE INDEX idx_auth_refresh_family ON auth_refresh_session(family_id);
