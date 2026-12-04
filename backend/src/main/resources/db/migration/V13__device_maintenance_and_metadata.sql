ALTER TABLE patrol_device ADD COLUMN maintenance_interval_days INT;
UPDATE patrol_device SET maintenance_interval_days=CASE WHEN device_type='weather_station' THEN 60 ELSE 30 END;
ALTER TABLE patrol_device ALTER COLUMN maintenance_interval_days SET NOT NULL,
    ADD CONSTRAINT chk_patrol_maintenance_interval CHECK (maintenance_interval_days BETWEEN 0 AND 3650);

CREATE FUNCTION init_patrol_device_maintenance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.maintenance_interval_days := coalesce(NEW.maintenance_interval_days,
        CASE WHEN NEW.device_type='weather_station' THEN 60 ELSE 30 END);
    IF NEW.next_maintenance_at IS NULL AND NEW.maintenance_interval_days>0 THEN
        NEW.next_maintenance_at := coalesce(NEW.installed_at,NEW.created_at,now())
            + NEW.maintenance_interval_days * interval '24 hours';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER init_patrol_device_maintenance BEFORE INSERT ON patrol_device
FOR EACH ROW EXECUTE FUNCTION init_patrol_device_maintenance();

-- The three kit slots mirror FieldDeviceGrid. Concave fields use the same seeded interior fallback.
CREATE FUNCTION populate_sim_kit_device(target BIGINT) RETURNS BIGINT LANGUAGE sql AS $$
    WITH positioned AS (
        SELECT d.id,f.name,
            CASE WHEN ST_Contains(f.geometry,point.geom) THEN point.geom
                 ELSE coalesce(ST_GeometryN(ST_GeneratePoints(f.geometry,1,
                      1+((hashtextextended(g.seed::text,0) & 2147483646)::int)),1),ST_PointOnSurface(f.geometry))
            END AS geom
        FROM patrol_device d JOIN field f ON f.id=d.field_id
        CROSS JOIN LATERAL (SELECT
            CASE d.device_type WHEN 'soil_multi_sensor' THEN .25 WHEN 'weather_station' THEN .75 ELSE .50 END AS x,
            CASE WHEN d.device_type IN ('soil_multi_sensor','weather_station') THEN .75 ELSE .25 END AS y,
            CASE d.device_type WHEN 'soil_multi_sensor' THEN 1 WHEN 'weather_station' THEN 2 ELSE 3 END AS seed) g
        CROSS JOIN LATERAL (SELECT ST_SetSRID(ST_MakePoint(
            ST_XMin(f.geometry)+(ST_XMax(f.geometry)-ST_XMin(f.geometry))*g.x,
            ST_YMin(f.geometry)+(ST_YMax(f.geometry)-ST_YMin(f.geometry))*g.y),4326) AS geom) point
        WHERE d.access_mode='simulated' AND d.device_sn LIKE 'SIM-KIT-%' AND (target IS NULL OR d.id=target)
    ), changed AS (
        UPDATE patrol_device d SET
            longitude=CASE WHEN d.longitude IS NULL OR d.latitude IS NULL THEN ST_X(p.geom) ELSE d.longitude END,
            latitude=CASE WHEN d.longitude IS NULL OR d.latitude IS NULL THEN ST_Y(p.geom) ELSE d.latitude END,
            install_location=coalesce(nullif(btrim(d.install_location),''),left(p.name || ' · ' ||
                CASE d.device_type WHEN 'soil_multi_sensor' THEN '1#土壤墒情监测桩'
                    WHEN 'weather_station' THEN '田间微气象观测站' WHEN 'drone' THEN '智能巡田起降坪'
                    ELSE '演示设备安装点' END,200)),
            brand=coalesce(nullif(btrim(d.brand),''),'花生平台 · 演示'),
            model=coalesce(nullif(btrim(d.model),''),CASE d.device_type
                WHEN 'soil_multi_sensor' THEN 'SIM-SOIL-M1' WHEN 'weather_station' THEN 'SIM-WX-M1'
                WHEN 'drone' THEN 'SIM-UAV-M1' ELSE 'SIM-KIT-M1' END),
            firmware_version=coalesce(nullif(btrim(d.firmware_version),''),'sim-1.0'),
            installed_at=coalesce(d.installed_at,d.created_at),
            next_maintenance_at=coalesce(d.next_maintenance_at,CASE WHEN d.maintenance_interval_days>0
                THEN coalesce(d.installed_at,d.created_at)+d.maintenance_interval_days*interval '24 hours' END)
        FROM positioned p WHERE d.id=p.id RETURNING d.id
    )
    SELECT count(*) FROM changed;
$$;
SELECT populate_sim_kit_device(NULL);

UPDATE patrol_device SET altitude_m=coalesce(altitude_m,0.0),
    current_phase=coalesce(nullif(btrim(current_phase),''),'地面待命')
WHERE access_mode='simulated' AND device_type='drone';

UPDATE patrol_device SET next_maintenance_at=coalesce(last_maintenance_at,installed_at)
    + maintenance_interval_days*interval '24 hours'
WHERE next_maintenance_at IS NULL AND maintenance_interval_days>0
  AND coalesce(last_maintenance_at,installed_at) IS NOT NULL;

UPDATE field SET field_capacity_vwc=24.00
WHERE name='东区3号田' AND soil_type='沙壤土' AND field_capacity_vwc=30.00;

CREATE UNIQUE INDEX uq_iot_maintenance_due_cycle ON iot_device_event(device_id,(payload->>'cycle'))
    WHERE event_type='maintenance_due';
CREATE INDEX idx_patrol_device_maintenance_due ON patrol_device(next_maintenance_at)
    WHERE status='active' AND maintenance_interval_days>0;
