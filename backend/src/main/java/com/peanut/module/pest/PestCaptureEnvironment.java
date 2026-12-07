package com.peanut.module.pest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.field.FieldService;
import com.peanut.module.field.FieldWeather;
import com.peanut.module.iot.AgronomyTelemetry;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class PestCaptureEnvironment {
    private static final Logger LOG = LoggerFactory.getLogger(PestCaptureEnvironment.class);
    private static final Map<String, String> METRICS = Map.of(
            "air_temp_c", "temperatureC", "air_humidity_pct", "humidityPct", "leaf_wetness_pct", "leafWetnessPct",
            "insect_count", "insectCount", "spore_count", "sporeCount");
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final FieldService fields;
    private final FieldWeather weather;
    private final AgronomyTelemetry telemetry;

    PestCaptureEnvironment(JdbcClient jdbc, ObjectMapper json, FieldService fields, FieldWeather weather,
            AgronomyTelemetry telemetry) {
        this.jdbc = jdbc;
        this.json = json;
        this.fields = fields;
        this.weather = weather;
        this.telemetry = telemetry;
    }

    record Capture(Instant time, String source, boolean live) {}

    ObjectNode snapshot(long field, Capture capture) {
        Instant at = capture.time();
        var snapshot = json.createObjectNode();
        snapshot.put("capturedAt", at.toString());
        snapshot.put("captureTimeSource", capture.source());
        var ages = snapshot.putObject("sensorAgeMinutes");
        var missing = snapshot.putObject("missingFlags");
        for (String key : METRICS.values()) absent(snapshot, ages, missing, key);
        absent(snapshot, ages, missing, "rainForecast");
        absent(snapshot, ages, missing, "consecutiveRain");
        snapshot.put("growthStage", fields.growthStageAt(field, at));

        var readings = new java.util.HashMap<String, AgronomyTelemetry.Reading>();
        var newest = jdbc.sql("""
                SELECT DISTINCT ON (m.key) m.key, (m.sample->>'value')::double precision,
                    (m.sample->>'timestamp')::timestamptz
                FROM patrol_device d CROSS JOIN LATERAL jsonb_each(d.latest_metrics) m(key,sample)
                WHERE d.field_id=:field AND d.access_mode='real' AND d.status='active' AND d.online
                    AND m.key IN (:keys) AND m.sample->>'quality'='good'
                    AND jsonb_typeof(m.sample->'value')='number'
                    AND (m.sample->>'timestamp')::timestamptz <= :capture
                ORDER BY m.key,(m.sample->>'timestamp')::timestamptz DESC,d.id DESC
                """).param("field", field).param("keys", METRICS.keySet())
                .param("capture", at.atOffset(ZoneOffset.UTC))
                .query((rs, n) -> new AgronomyTelemetry.Reading(rs.getString(1), rs.getDouble(2), "real",
                        rs.getObject(3, OffsetDateTime.class).toInstant())).list();
        newest.forEach(row -> readings.put(row.metric(), row));

        if (!capture.live()) {
            boolean hasDevices = jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM patrol_device WHERE field_id=:field AND access_mode='real' AND status='active')
                    """).param("field", field).query(Boolean.class).single();
            if (hasDevices) {
                telemetry.captureMetrics(field, java.util.List.copyOf(METRICS.keySet()), at).forEach((key, row) ->
                        readings.merge(key, row, (old, value) -> old.time().isAfter(value.time()) ? old : value));
            }
        }
        readings.forEach((key, sample) -> {
            String output = METRICS.get(key);
            if (output != null) measurement(snapshot, ages, missing, output, sample.value(), sample.time(), at);
        });

        try {
            var observed = weather.atCapture(field, at, capture.live());
            var current = observed.observation();
            if (current != null) {
                if (missing.path("temperatureC").asBoolean())
                    measurement(snapshot, ages, missing, "temperatureC", current.value(), current.time(), at);
                if (current.humidityPct() != null && missing.path("humidityPct").asBoolean())
                    measurement(snapshot, ages, missing, "humidityPct", current.humidityPct(), current.time(), at);
            }
            var days = observed.days();
            var known = days.stream().filter(day -> day.precipitationMm() != null
                    || day.precipitationProbabilityPct() != null).toList();
            if (!known.isEmpty()) {
                flag(snapshot, ages, missing, "rainForecast", known.stream().anyMatch(PestCaptureEnvironment::rain),
                        observed.fetchedAt(), at);
            }
            if (known.size() == 2 && known.getFirst().date().plusDays(1).equals(known.getLast().date())) {
                flag(snapshot, ages, missing, "consecutiveRain", known.stream().allMatch(PestCaptureEnvironment::rain),
                        observed.fetchedAt(), at);
            }
        } catch (org.springframework.web.client.RestClientException unavailable) {
            LOG.debug("Capture weather unavailable for field {}", field, unavailable);
        }
        return snapshot;
    }

    private static boolean rain(FieldWeather.Day day) {
        return day.precipitationMm() != null && day.precipitationMm() >= 1
                || day.precipitationProbabilityPct() != null && day.precipitationProbabilityPct() >= 60;
    }

    private static void absent(ObjectNode snapshot, ObjectNode ages, ObjectNode missing, String key) {
        snapshot.putNull(key);
        ages.putNull(key);
        missing.put(key, true);
    }

    private static void measurement(ObjectNode snapshot, ObjectNode ages, ObjectNode missing, String key,
            double value, Instant time, Instant at) {
        double age = Duration.between(time, at).toSeconds() / 60.0;
        ages.put(key, age);
        if (age < 0 || age >= 180 || !Double.isFinite(value)
                || key.endsWith("Pct") && (value < 0 || value > 100)
                || key.endsWith("Count") && value < 0) return;
        snapshot.put(key, value);
        missing.put(key, false);
    }

    private static void flag(ObjectNode snapshot, ObjectNode ages, ObjectNode missing, String key,
            boolean present, Instant issued, Instant at) {
        snapshot.put(key, present);
        ages.put(key, Math.max(0, Duration.between(issued, at).toSeconds()/60.0));
        missing.put(key, false);
    }
}
