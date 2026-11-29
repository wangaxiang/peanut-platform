INSERT INTO iot_metric_definition(code,display_name,category,canonical_unit,precision_digits,recommended_min,recommended_max,display_order,description)
VALUES ('soil_moisture_legacy_pct','土壤湿度（旧协议）','soil','%',1,0,100,21,'保留旧协议百分比，不等同于体积含水率');

UPDATE iot_device_type SET capability_schema=jsonb_set(capability_schema,'{metrics}',
    (capability_schema->'metrics') || '["soil_moisture_legacy_pct"]'::jsonb) WHERE code='sensor';

INSERT INTO iot_device_metric_capability(device_id,metric_code)
SELECT id,'soil_moisture_legacy_pct' FROM patrol_device WHERE device_type='sensor';

CREATE TABLE iot_telemetry_sequence (
    device_id BIGINT NOT NULL REFERENCES patrol_device(id) ON DELETE CASCADE,
    boot_id VARCHAR(80) NOT NULL,
    sequence_no BIGINT NOT NULL,
    PRIMARY KEY (device_id,boot_id)
);

INSERT INTO iot_telemetry_sequence(device_id,boot_id,sequence_no)
SELECT device_id,boot_id,max(sequence_no) FROM iot_telemetry_dedupe
WHERE boot_id IS NOT NULL AND sequence_no IS NOT NULL GROUP BY device_id,boot_id;
