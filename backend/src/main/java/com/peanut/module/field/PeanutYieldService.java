package com.peanut.module.field;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PeanutYieldService {
    public record CalibrationRequest(LocalDate harvestDate, BigDecimal actualYieldKgPerMu, String notes) {}

    private static final double DEFAULT_POTENTIAL_YIELD = 350.0;
    private static final double DEFAULT_PEANUT_PRICE = 8.60;

    private final FieldService fields;
    private final FieldOverview overview;
    private final FieldWeather weather;
    private final PeanutAgronomyRadar radar;
    private final DemoScenarioService scenarios;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    PeanutYieldService(
            FieldService fields,
            FieldOverview overview,
            FieldWeather weather,
            PeanutAgronomyRadar radar,
            DemoScenarioService scenarios,
            JdbcClient jdbc,
            ObjectMapper json,
            Clock clock) {
        this.fields = fields;
        this.overview = overview;
        this.weather = weather;
        this.radar = radar;
        this.scenarios = scenarios;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock.withZone(Agronomy.ZONE);
    }

    public PeanutYieldEngine.Evaluation evaluate(long fieldId) {
        return scenarios.with(scenarios.snapshot(), () -> PeanutYieldEngine.evaluate(assembleInput(fieldId)));
    }

    public PeanutYieldEngine.Evaluation simulate(long fieldId, PeanutYieldEngine.WhatIfAction action) {
        return scenarios.with(scenarios.snapshot(), () -> PeanutYieldEngine.simulateAction(assembleInput(fieldId), action));
    }

    public PeanutYieldEngine.Evaluation calibrate(long fieldId, CalibrationRequest req) {
        if (req == null || req.actualYieldKgPerMu() == null
                || req.actualYieldKgPerMu().compareTo(new BigDecimal("0.1")) < 0
                || req.actualYieldKgPerMu().compareTo(new BigDecimal("2000")) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "实收干果亩产须在 0.1–2000 kg/亩之间");
        }
        LocalDate date = req.harvestDate() != null ? req.harvestDate() : LocalDate.now(clock);
        if (date.isAfter(LocalDate.now(clock).plusDays(7))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "收获日期不能晚于当前日期");
        }
        var currentEval = scenarios.live(() -> evaluate(fieldId));
        BigDecimal predicted = currentEval.estimatedYieldKgPerMu().max(new BigDecimal("1.00"));
        BigDecimal actual = req.actualYieldKgPerMu().setScale(2, RoundingMode.HALF_UP);
        BigDecimal errorPct = actual.subtract(predicted)
                .divide(actual, 4, RoundingMode.HALF_UP)
                .movePointRight(2)
                .setScale(2, RoundingMode.HALF_UP)
                .max(new BigDecimal("-999.99")).min(new BigDecimal("999.99"));
        String notes = req.notes() == null ? null : req.notes().trim();
        if (notes != null && notes.length() > 240) notes = notes.substring(0, 240);

        jdbc.sql("""
                INSERT INTO field_yield_calibration
                    (field_id, harvest_date, actual_yield_kg_per_mu, predicted_yield_kg_per_mu, error_pct, notes)
                VALUES (:fieldId, :harvestDate, :actual, :predicted, :errorPct, :notes)
                """)
                .param("fieldId", fieldId)
                .param("harvestDate", date)
                .param("actual", actual)
                .param("predicted", predicted)
                .param("errorPct", errorPct)
                .param("notes", notes)
                .update();

        return evaluate(fieldId);
    }

    private PeanutYieldEngine.Input assembleInput(long fieldId) {
        var field = fields.get(fieldId);
        var metrics = overview.metrics(List.of(fieldId)).stream().findFirst()
                .orElseThrow(() -> FieldService.fieldNotFound(fieldId));
        var air = weather.current(fieldId);
        var forecastDays = weather.radarDays(fieldId);
        var radarReport = radar.read(fieldId);
        var scene = scenarios.status();
        LocalDate today = scene.active() ? scene.simulatedDate() : LocalDate.now(clock);

        // 1. 经济基准参数（潜力亩产 & 参考收购价）
        var econ = jdbc.sql("""
                SELECT target_yield_kg_per_mu, peanut_price_yuan_per_kg
                FROM field_economics_profile WHERE field_id=:id
                """).param("id", fieldId).query((r, n) -> new double[]{
                r.getDouble("target_yield_kg_per_mu"), r.getDouble("peanut_price_yuan_per_kg")
        }).optional().orElse(new double[]{DEFAULT_POTENTIAL_YIELD, DEFAULT_PEANUT_PRICE});

        // 2. 历年收获实测自校准记录
        var calRows = jdbc.sql("""
                SELECT actual_yield_kg_per_mu, predicted_yield_kg_per_mu, error_pct
                FROM field_yield_calibration WHERE field_id=:id
                ORDER BY harvest_date ASC, id ASC
                """).param("id", fieldId).query((r, n) -> new double[]{
                r.getDouble("actual_yield_kg_per_mu"),
                r.getDouble("predicted_yield_kg_per_mu"),
                r.getDouble("error_pct")
        }).list();
        var ratios = calRows.stream().map(row -> row[0] / Math.max(1.0, row[1])).toList();
        double calFactor = PeanutYieldEngine.updatedCalibrationFactor(ratios);
        Double lastActual = calRows.isEmpty() ? null : calRows.getLast()[0];
        Double lastError = calRows.isEmpty() ? null : calRows.getLast()[2];

        // 3. 季内病虫害识别统计
        LocalDate sinceDate = field.sowDate() != null ? field.sowDate().minusDays(7) : LocalDate.now(clock).minusDays(180);
        var pestStats = jdbc.sql("""
                SELECT
                    count(*) FILTER (WHERE handling_status <> 'treated' AND severity = 'high') AS pending_high,
                    count(*) FILTER (WHERE handling_status <> 'treated' AND severity = 'medium') AS pending_medium,
                    count(*) FILTER (WHERE handling_status <> 'treated' AND severity = 'low') AS pending_low,
                    count(*) FILTER (WHERE handling_status = 'treated') AS treated_count,
                    bool_or(handling_status <> 'treated' AND (
                        coalesce(expert_pest_name,'') IN ('叶斑病','锈病')
                        OR detections::text LIKE '%"叶斑病"%'
                        OR detections::text LIKE '%"锈病"%'
                    )) AS has_foliar,
                    bool_or(handling_status <> 'treated' AND (
                        coalesce(expert_pest_name,'') IN ('白绢病','茎腐病')
                        OR detections::text LIKE '%"白绢病"%'
                        OR detections::text LIKE '%"茎腐病"%'
                    )) AS has_soil_disease
                FROM pest_detection
                WHERE field_id=:id AND expert_status <> 'rejected' AND handling_status <> 'ignored'
                  AND created_at >= :since
                """)
                .param("id", fieldId)
                .param("since", sinceDate.atStartOfDay(Agronomy.ZONE).toOffsetDateTime())
                .query((r, n) -> Map.of(
                        "ph", r.getInt("pending_high"),
                        "pm", r.getInt("pending_medium"),
                        "pl", r.getInt("pending_low"),
                        "tr", r.getInt("treated_count"),
                        "foliar", r.getBoolean("has_foliar") ? 1 : 0,
                        "soil", r.getBoolean("has_soil_disease") ? 1 : 0))
                .single();

        // 4. 季内农事、水肥、处方与补钙/控旺状态
        var mgmt = jdbc.sql("""
                SELECT
                    EXISTS (SELECT 1 FROM farm_event WHERE field_id=:id AND event_type='foliar_calcium' AND event_date >= :sinceDate)
                    OR EXISTS (SELECT 1 FROM irrigation_task WHERE field_id=:id AND status='done' AND created_at >= :sinceTs
                        AND (coalesce((actual_fertilizer->>'caKg')::numeric, (actual_fertilizer->>'ca_kg')::numeric, 0) > 0
                             OR coalesce((fertilizer->>'caKg')::numeric, (fertilizer->>'ca_kg')::numeric, 0) > 0)) AS has_calcium,
                    EXISTS (SELECT 1 FROM farm_event WHERE field_id=:id AND event_type='growth_control' AND event_date >= :sinceDate) AS has_growth_ctrl,
                    (SELECT count(*) FROM irrigation_task WHERE field_id=:id AND status='done' AND created_at >= :sinceTs) AS irr_count,
                    (SELECT count(*) FROM irrigation_event_log WHERE field_id=:id AND event_type='rain_skip' AND created_at >= :sinceTs) AS rain_skip_count,
                    (SELECT count(*) FROM prescription_map WHERE field_id=:id AND status IN ('confirmed','executing','executed') AND created_at >= :sinceTs) AS rx_count
                """)
                .param("id", fieldId)
                .param("sinceDate", sinceDate)
                .param("sinceTs", sinceDate.atStartOfDay(Agronomy.ZONE).toOffsetDateTime())
                .query((r, n) -> new int[]{
                        r.getBoolean("has_calcium") ? 1 : 0,
                        r.getBoolean("has_growth_ctrl") ? 1 : 0,
                        r.getInt("irr_count"),
                        r.getInt("rain_skip_count"),
                        r.getInt("rx_count")
                }).single();

        // 5. 空间分区（取最新一份有效处方网格）
        var zones = loadZones(fieldId);

        boolean moistureTrusted = !metrics.moistureStale() && ("real".equals(metrics.moistureSource()) || scene.active());
        boolean moistureSim = "simulated".equals(metrics.moistureSource());
        boolean soilTempTrusted = !metrics.soilTempStale() && ("real".equals(metrics.soilTempSource()) || scene.active());
        var ndviNode = (!metrics.ndviStale() || scene.active()) ? metrics.ndviStats() : null;
        Integer ndviAgeDays = (ndviNode != null && metrics.ndviAt() != null)
                ? (int) Math.max(0, ChronoUnit.DAYS.between(metrics.ndviAt().atZoneSameInstant(Agronomy.ZONE).toLocalDate(), today))
                : null;

        return new PeanutYieldEngine.Input(
                fieldId,
                field.name(),
                field.areaMu() == null ? 0.0 : field.areaMu().doubleValue(),
                field.soilType(),
                field.variety(),
                scene.active() ? 125 : field.varietyCycleDays(),
                field.currentGrowthStage(),
                field.daysAfterSow(),
                econ[0],
                econ[1],
                calFactor,
                calRows.size(),
                lastActual,
                lastError,
                metrics.relativeFcPct(),
                moistureTrusted,
                moistureSim,
                metrics.soilTempC(),
                soilTempTrusted,
                air == null ? null : air.value(),
                air == null ? null : air.humidityPct(),
                forecastDays,
                num(ndviNode, "mean"),
                num(ndviNode, "green_pct"),
                num(ndviNode, "yellow_pct"),
                num(ndviNode, "red_pct"),
                ndviAgeDays,
                metrics.ndviSimulated(),
                zones,
                pestStats.get("ph"),
                pestStats.get("pm"),
                pestStats.get("pl"),
                pestStats.get("tr"),
                pestStats.get("foliar") == 1,
                pestStats.get("soil") == 1,
                mgmt[0] == 1,
                mgmt[1] == 1,
                mgmt[2],
                mgmt[3],
                mgmt[4],
                radarReport.aflatoxin().score(),
                radarReport.aflatoxin().level(),
                radarReport.growthControl().status(),
                scene.active(),
                scene.code(),
                scene.name());
    }

    private List<PeanutYieldEngine.ZoneInput> loadZones(long fieldId) {
        var raw = jdbc.sql("""
                SELECT zones::text FROM prescription_map
                WHERE field_id=:id AND zones IS NOT NULL
                ORDER BY created_at DESC, id DESC LIMIT 1
                """).param("id", fieldId).query(String.class).optional().orElse(null);
        if (raw == null) return List.of();
        try {
            JsonNode root = json.readTree(raw);
            JsonNode features = root.path("features");
            if (!features.isArray() || features.size() < 2) return List.of();
            var list = new ArrayList<PeanutYieldEngine.ZoneInput>();
            for (JsonNode feat : features) {
                JsonNode p = feat.path("properties");
                String id = p.hasNonNull("zone_id") ? "分区 #" + p.path("zone_id").asText() : "管理区";
                double area = p.hasNonNull("area_mu") ? p.path("area_mu").asDouble(1.0) : 1.0;
                Double ndvi = num(p, "mean_ndvi") != null ? num(p, "mean_ndvi") : num(p, "ndvi_mean");
                int pests = p.hasNonNull("pest_count") ? p.path("pest_count").asInt(0) : 0;
                list.add(new PeanutYieldEngine.ZoneInput(id, area, ndvi, pests));
            }
            return List.copyOf(list);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static Double num(JsonNode node, String key) {
        return node != null && node.hasNonNull(key) && node.get(key).isNumber() ? node.get(key).asDouble() : null;
    }
}
