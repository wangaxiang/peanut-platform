ALTER TABLE pest_detection
    ADD COLUMN severity VARCHAR(16) NOT NULL DEFAULT 'low' CHECK (severity IN ('none', 'low', 'medium', 'high')),
    ADD COLUMN handling_status VARCHAR(20) NOT NULL DEFAULT 'pending' CHECK (handling_status IN ('pending', 'confirmed', 'treated', 'ignored')),
    ADD COLUMN is_simulated BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN image_width INT,
    ADD COLUMN image_height INT,
    ADD COLUMN location_lng DOUBLE PRECISION,
    ADD COLUMN location_lat DOUBLE PRECISION,
    ADD COLUMN location_source VARCHAR(20) CHECK (location_source IN ('flight_geotiff', 'exif_gps', 'manual_pick')),
    ADD COLUMN expert_status VARCHAR(20) NOT NULL DEFAULT 'unreviewed' CHECK (expert_status IN ('unreviewed', 'agreed', 'revised', 'rejected')),
    ADD COLUMN expert_pest_name VARCHAR(60),
    ADD COLUMN expert_advice TEXT,
    ADD COLUMN expert_reviewer VARCHAR(60),
    ADD COLUMN expert_reviewed_at TIMESTAMPTZ,
    ADD COLUMN treated_event_id BIGINT REFERENCES farm_event(id) ON DELETE SET NULL,
    ADD COLUMN treated_at TIMESTAMPTZ,
    ADD CHECK ((location_lng IS NULL AND location_lat IS NULL AND location_source IS NULL)
        OR (location_lng IS NOT NULL AND location_lat IS NOT NULL AND location_source IS NOT NULL
            AND location_lng BETWEEN -180 AND 180 AND location_lat BETWEEN -90 AND 90));

CREATE TABLE pest_alert_log (
    id BIGSERIAL PRIMARY KEY,
    field_id BIGINT NOT NULL REFERENCES field(id) ON DELETE CASCADE,
    detection_id BIGINT NOT NULL REFERENCES pest_detection(id) ON DELETE CASCADE,
    pest_name VARCHAR(60) NOT NULL,
    pest_type VARCHAR(20) NOT NULL,
    severity VARCHAR(16) NOT NULL,
    is_simulated BOOLEAN NOT NULL DEFAULT FALSE,
    channel VARCHAR(30) NOT NULL DEFAULT 'platform',
    message TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_pest_alert_dedup ON pest_alert_log(field_id, pest_name, created_at DESC);
CREATE INDEX idx_pest_alert_detection ON pest_alert_log(detection_id);
CREATE INDEX idx_pest_detection_image ON pest_detection(image_url);
CREATE INDEX idx_pest_detection_flight ON pest_detection(flight_id);
