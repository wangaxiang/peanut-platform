ALTER TABLE pest_detection
    ADD COLUMN inference_engine VARCHAR(32),
    ADD COLUMN inference_ms INT,
    ADD COLUMN slicing_mode VARCHAR(24),
    ADD COLUMN slicing_tiles INT,
    ADD COLUMN suspected_detections JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN video_summary JSONB,
    ADD COLUMN ndvi_stress_zones JSONB,
    ADD COLUMN device_id BIGINT REFERENCES patrol_device(id) ON DELETE SET NULL,
    ADD COLUMN env_snapshot JSONB,
    ADD COLUMN fusion_result JSONB,
    ADD COLUMN image_phash VARCHAR(32),
    ADD COLUMN uncertainty_score DOUBLE PRECISION,
    ADD COLUMN tta_disagreement DOUBLE PRECISION,
    ADD COLUMN priority_score DOUBLE PRECISION,
    ADD COLUMN priority_reasons JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN expert_boxes JSONB;

-- Preserve historical source values even on databases populated before any source constraint.
DO $$
DECLARE old_check record;
BEGIN
    FOR old_check IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = 'pest_detection'::regclass AND contype = 'c'
          AND conkey = ARRAY[(SELECT attnum FROM pg_attribute
                              WHERE attrelid = 'pest_detection'::regclass AND attname = 'source')]
    LOOP
        EXECUTE format('ALTER TABLE pest_detection DROP CONSTRAINT IF EXISTS %I', old_check.conname);
    END LOOP;
END $$;

ALTER TABLE pest_detection
    ADD CONSTRAINT pest_detection_source_check
    CHECK (source IN ('flight','demo','manual_upload','video_patrol','iot_trap')) NOT VALID;

CREATE INDEX idx_pest_detection_priority ON pest_detection (handling_status, expert_status, priority_score DESC);
CREATE INDEX idx_pest_detection_phash ON pest_detection (field_id, image_phash);
