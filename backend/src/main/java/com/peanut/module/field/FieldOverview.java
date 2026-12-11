package com.peanut.module.field;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class FieldOverview {
    public record Metrics(long fieldId, Double relativeFcPct, String moistureSource, OffsetDateTime moistureAt,
                   Double soilTempC, String soilTempSource, OffsetDateTime soilTempAt,
                   JsonNode ndviStats, OffsetDateTime ndviAt, boolean ndviSimulated, long onlineDeviceCount,
                   long activeAlertCount, long unclosedAlertCount, boolean moistureStale,
                   boolean soilTempStale, boolean ndviStale, Double moistureVwc) {
        Double currentMoisture() {
            return !moistureStale && "real".equals(moistureSource) ? relativeFcPct : null;
        }
    }
    record Summary(Metrics metrics, FieldWeather.Forecast forecast) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final DemoScenarioService scenarios;

    FieldOverview(JdbcClient jdbc, ObjectMapper json, Clock clock,DemoScenarioService scenarios) {
        this.scenarios=scenarios;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public List<Metrics> metrics(List<Long> ids) {
        if (ids != null && ids.isEmpty()) return List.of();
        var query = jdbc.sql("""
                SELECT f.id, f.field_capacity_vwc::double precision AS field_capacity_vwc, moisture.value AS moisture_vwc,
                    moisture.source AS moisture_source, moisture.sample_at AS moisture_at,
                    soil_temp.value AS soil_c, soil_temp.source AS soil_source, soil_temp.sample_at AS soil_at,
                    flight.ndvi_stats, flight.sample_at AS ndvi_at, flight.simulated AS ndvi_simulated,
                    devices.online_count + water.online_count AS online_count, alerts.active_count, alerts.unclosed_count
                FROM field f
                LEFT JOIN LATERAL (
                    SELECT (reading->>'value')::double precision AS value, access_mode AS source,
                        (reading->>'timestamp')::timestamptz AS sample_at
                    FROM patrol_device d
                    CROSS JOIN LATERAL (SELECT d.latest_metrics->'soil_moisture_vwc_pct' AS reading) latest
                    WHERE d.field_id=f.id AND d.status='active' AND jsonb_typeof(reading->'value')='number'
                        AND reading->>'quality'='good'
                    ORDER BY sample_at DESC NULLS LAST, d.id DESC LIMIT 1
                ) moisture ON true
                LEFT JOIN LATERAL (
                    SELECT (reading->>'value')::double precision AS value, access_mode AS source,
                        (reading->>'timestamp')::timestamptz AS sample_at
                    FROM patrol_device d
                    CROSS JOIN LATERAL (SELECT d.latest_metrics->'soil_temp_c' AS reading) latest
                    WHERE d.field_id=f.id AND d.status='active' AND jsonb_typeof(reading->'value')='number'
                        AND reading->>'quality'='good'
                    ORDER BY sample_at DESC NULLS LAST, d.id DESC LIMIT 1
                ) soil_temp ON true
                LEFT JOIN LATERAL (
                    SELECT p.ndvi_stats,coalesce(p.end_time,p.created_at) AS sample_at,
                           d.access_mode='simulated' OR p.raw_image_path LIKE 'demo/%' AS simulated
                    FROM patrol_flight p LEFT JOIN patrol_device d ON d.id=p.drone_device_id
                    WHERE p.field_id=f.id AND p.status='done' AND p.ndvi_stats IS NOT NULL
                    ORDER BY sample_at DESC,p.id DESC LIMIT 1
                ) flight ON true
                CROSS JOIN LATERAL (
                    SELECT count(*) AS online_count FROM patrol_device WHERE field_id=f.id AND status='active' AND online
                ) devices
                CROSS JOIN LATERAL (
                    SELECT count(*) AS online_count FROM irrigation_device WHERE field_id=f.id AND online
                ) water
                CROSS JOIN LATERAL (
                    SELECT count(*) FILTER (WHERE status IN ('active','acknowledged')) AS active_count,
                           count(*) FILTER (WHERE status <> 'closed') AS unclosed_count
                    FROM iot_alert WHERE field_id=f.id
                ) alerts
                """ + (ids == null ? "" : " WHERE f.id IN (:ids)") + " ORDER BY f.id");
        if (ids != null) query.param("ids", ids);
        Instant cutoff = clock.instant().minus(24,ChronoUnit.HOURS);
        var scenario=scenarios.snapshot();
        return query.query((rs, row) -> scenarios.metrics(scenario,new Metrics(rs.getLong("id"),
                Agronomy.relativeFc(Agronomy.VWC_METRIC,rs.getObject("moisture_vwc",Double.class),
                        rs.getObject("field_capacity_vwc",Double.class)).stream().boxed().findFirst().orElse(null),
                rs.getString("moisture_source"), rs.getObject("moisture_at", OffsetDateTime.class),
                rs.getObject("soil_c", Double.class), rs.getString("soil_source"), rs.getObject("soil_at", OffsetDateTime.class),
                ndvi(rs.getString("ndvi_stats")), rs.getObject("ndvi_at", OffsetDateTime.class),
                rs.getBoolean("ndvi_simulated"),rs.getLong("online_count"), rs.getLong("active_count"), rs.getLong("unclosed_count"),
                stale(rs.getObject("moisture_at",OffsetDateTime.class),cutoff),
                stale(rs.getObject("soil_at",OffsetDateTime.class),cutoff),
                stale(rs.getObject("ndvi_at",OffsetDateTime.class),cutoff),rs.getObject("moisture_vwc",Double.class)),rs.getObject("field_capacity_vwc",Double.class),json)).list();
    }

    private static boolean stale(OffsetDateTime sampledAt,Instant cutoff) {
        return sampledAt == null || sampledAt.toInstant().isBefore(cutoff);
    }

    private JsonNode ndvi(String value) {
        if (value == null) return null;
        try {
            return json.readTree(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Unreadable NDVI snapshot", invalid);
        }
    }
}
