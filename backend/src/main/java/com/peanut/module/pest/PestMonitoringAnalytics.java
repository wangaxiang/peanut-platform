package com.peanut.module.pest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.field.FieldWeather;
import com.peanut.module.iot.AgronomyTelemetry;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class PestMonitoringAnalytics {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Set<String> AIRBORNE = Set.of("叶斑病","锈病","蚜虫","红蜘蛛");
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final FieldWeather weather;
    private final AgronomyTelemetry telemetry;

    PestMonitoringAnalytics(JdbcClient jdbc, ObjectMapper json, Clock clock, FieldWeather weather,
                            AgronomyTelemetry telemetry) {
        this.jdbc=jdbc; this.json=json; this.clock=clock; this.weather=weather; this.telemetry=telemetry;
    }

    record Daily(LocalDate date, long diseaseCount, long insectCount, long totalInstances,
                 double insectCountIot, double sporeCount) {}
    record Counts(long disease, long insect, long instances, boolean includesSimulated) {}
    record Warning(boolean active, long recentCount, long baselineCount, Double increasePct) {}

    Map<String, Object> trend(List<Long> fields) {
        var scope = PestWorkbench.scope(fields);
        LocalDate today = LocalDate.now(clock.withZone(ZONE));
        LocalDate start = today.minusDays(13);
        var daily = new HashMap<LocalDate, Counts>();
        List<Long> visible = fields == null ? jdbc.sql("SELECT id FROM field").query(Long.class).list() : fields;
        jdbc.sql("""
                SELECT day, count(*) FILTER (WHERE type='disease'),count(*) FILTER (WHERE type='insect'),count(*),bool_or(is_simulated)
                FROM (
                    SELECT (created_at AT TIME ZONE 'Asia/Shanghai')::date AS day,is_simulated,
                        CASE WHEN expert_boxes IS NULL AND expert_pest_name IS NOT NULL THEN
                            CASE WHEN expert_pest_name IN ('叶斑病','锈病','茎腐病','白绢病') THEN 'disease' ELSE 'insect' END
                        ELSE box->>'type' END AS type
                    FROM pest_detection CROSS JOIN LATERAL jsonb_array_elements(
                        COALESCE(expert_boxes, CASE WHEN jsonb_typeof(detections)='array' THEN detections ELSE '[]'::jsonb END)
                    ) box
                """ + scope.where() + """
                    AND handling_status<>'ignored' AND expert_status<>'rejected'
                    AND created_at>=:start AND created_at<:end
                ) instances GROUP BY day ORDER BY day
                """).params(scope.params()).param("start", start.atStartOfDay(ZONE).toOffsetDateTime())
                .param("end", today.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime())
                .query((rs, n) -> daily.put(rs.getObject(1, LocalDate.class),
                        new Counts(rs.getLong(2),rs.getLong(3),rs.getLong(4),rs.getBoolean(5)))).list();
        var devices = new HashMap<LocalDate, Map<String, Double>>();
        for (long field : visible) {
            telemetry.pestDaily(field, start.atStartOfDay(ZONE).toInstant(), today.plusDays(1).atStartOfDay(ZONE).toInstant())
                    .forEach(row -> devices.computeIfAbsent(row.time().atZone(ZONE).toLocalDate(), ignored -> new HashMap<>())
                            .merge(row.metric(), row.value(), Double::sum));
        }
        List<Daily> series = new ArrayList<>();
        for (int i=0; i<14; i++) {
            LocalDate date = start.plusDays(i);
            var count = daily.getOrDefault(date, new Counts(0,0,0,false));
            var device = devices.getOrDefault(date, Map.of());
            series.add(new Daily(date, count.disease, count.insect, count.instances,
                    device.getOrDefault("insect_count", 0.0), device.getOrDefault("spore_count", 0.0)));
        }
        // Use identification records, rather than densely annotated boxes, for the early-warning count.
        var records = jdbc.sql("""
                SELECT count(*) FILTER (WHERE created_at>=:recent), count(*) FILTER (WHERE created_at<:recent)
                FROM pest_detection
                """ + scope.where() + """
                AND handling_status<>'ignored' AND expert_status<>'rejected'
                AND jsonb_array_length(COALESCE(expert_boxes, CASE WHEN jsonb_typeof(detections)='array' THEN detections ELSE '[]'::jsonb END))>0
                AND created_at>=:baseline AND created_at<:end
                """).params(scope.params()).param("recent", today.minusDays(2).atStartOfDay(ZONE).toOffsetDateTime())
                .param("baseline", today.minusDays(6).atStartOfDay(ZONE).toOffsetDateTime())
                .param("end", today.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime())
                .query((rs,n) -> warning(rs.getLong(1), rs.getLong(2))).single();
        var report = new LinkedHashMap<String,Object>();
        report.put("dailySeries", series);
        report.put("includesSimulated", daily.values().stream().anyMatch(Counts::includesSimulated));
        report.put("outbreakWarning", records);
        if (records.active()) {
            String dominant = jdbc.sql("""
                    SELECT COALESCE(CASE WHEN expert_boxes IS NULL THEN expert_pest_name END, box->>'name') AS name
                    FROM pest_detection CROSS JOIN LATERAL jsonb_array_elements(
                        COALESCE(expert_boxes, CASE WHEN jsonb_typeof(detections)='array' THEN detections ELSE '[]'::jsonb END)
                    ) box
                    """ + scope.where() + """
                    AND handling_status<>'ignored' AND expert_status<>'rejected'
                    AND created_at>=:recent AND created_at<:end
                    GROUP BY 1 HAVING COALESCE(CASE WHEN expert_boxes IS NULL THEN expert_pest_name END, box->>'name') IS NOT NULL
                    ORDER BY count(DISTINCT id) DESC,name LIMIT 1
                    """).params(scope.params()).param("recent", today.minusDays(2).atStartOfDay(ZONE).toOffsetDateTime())
                    .param("end", today.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime())
                    .query(String.class).optional().orElse(null);
            report.put("dominantPest", dominant);
        }
        return report;
    }

    static Warning warning(long recent, long prior) {
        Double growth = prior == 0 ? null : Math.round((recent/3.0/(prior/4.0)-1)*1000)/10.0;
        return new Warning(recent >= 3 && (prior == 0 || recent * 4.0 >= 1.8 * prior * 3.0), recent, prior, growth);
    }

    record Efficacy(double beforeAreaRatio, double afterAreaRatio, double reductionPct, long daysAfterTreatment,
                    long baselineDetectionId, long followUpDetectionId, String comment) {}
    private record Observation(long id, OffsetDateTime date, String main, JsonNode boxes, Integer width, Integer height) {}

    Efficacy efficacy(PestWorkbench.Detection item) {
        if (Set.of("rejected").contains(item.expertStatus()) || "ignored".equals(item.handlingStatus())) return null;
        if (item.createdAt() == null) return null;
        String name = item.expertPestName() != null ? item.expertPestName() : PestBoxes.primary(PestBoxes.effective(item));
        if (name == null) return null;
        boolean baseline = item.treatedAt() != null;
        String direction = baseline ? "created_at>=:at+interval '24 hours' AND created_at<=:at+interval '504 hours' ORDER BY created_at,id"
                : "treated_at>=:at-interval '504 hours' AND treated_at<=:at-interval '24 hours' ORDER BY treated_at DESC,id DESC";
        var rows = jdbc.sql("""
                SELECT id,created_at,treated_at,image_width,image_height,expert_pest_name,expert_boxes,detections
                FROM pest_detection WHERE field_id=:field AND id<>:id AND is_simulated=:sim
                    AND handling_status<>'ignored' AND expert_status<>'rejected' AND
                """ + direction).param("field", item.fieldId()).param("id", item.id()).param("sim", item.simulated())
                .param("at", baseline ? item.treatedAt() : item.createdAt()).query((rs,n) -> {
                    String custom = rs.getString("expert_boxes"), override = rs.getString("expert_pest_name");
                    JsonNode boxes = tree(custom != null ? custom : rs.getString("detections"));
                    String primary = override != null ? override : PestBoxes.primary(boxes);
                    return new Observation(rs.getLong("id"), rs.getObject(baseline ? "created_at" : "treated_at", OffsetDateTime.class),
                            primary, selected(boxes, name, custom == null && override != null),
                            rs.getObject("image_width", Integer.class), rs.getObject("image_height", Integer.class));
                }).list();
        double mine = PestBoxes.ratio(selected(PestBoxes.effective(item), name, item.expertBoxes() == null && item.expertPestName() != null),
                item.imageWidth(), item.imageHeight());
        for (var other : rows) {
            if (!name.equals(other.main) || other.width == null || other.height == null
                    || item.imageWidth() == null || item.imageHeight() == null) continue;
            double ratio = PestBoxes.ratio(other.boxes, other.width, other.height);
            double before = baseline ? mine : ratio, after = baseline ? ratio : mine;
            if (before <= 0) continue;
            double reduction = Math.round((1-after/before)*1000)/10.0;
            long days = ChronoUnit.DAYS.between(baseline ? item.treatedAt() : other.date,
                    baseline ? other.date : item.createdAt());
            return new Efficacy(before, after, reduction, days, baseline ? item.id() : other.id,
                    baseline ? other.id : item.id(), reduction >= 60 ? "病斑覆盖估计压减显著，继续定点复查。"
                    : reduction >= 20 ? "病斑覆盖估计有所缓解，建议继续复查。"
                    : "观察压减偏弱，建议核查施药覆盖、取样条件及抗药性。");
        }
        return null;
    }

    private JsonNode selected(JsonNode boxes, String name, boolean override) {
        var result = json.createArrayNode();
        for (var box : boxes) if (override || name.equals(box.path("name").asText())) result.add(box);
        return result;
    }

    private JsonNode tree(String raw) {
        try { return json.readTree(raw); }
        catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Invalid stored detection", failure);
        }
    }

    Map<String, Object> spread(List<Map<String, Object>> points) {
        var winds = new HashMap<Long, FieldWeather.Wind>();
        var sectors = new ArrayList<Map<String,Object>>();
        int missing = 0;
        for (var point : points) {
            if (Boolean.TRUE.equals(point.get("is_simulated")) || point.get("pest_name") == null
                    || !AIRBORNE.contains(point.get("pest_name"))) continue;
            if (!(point.get("field_id") instanceof Number field)) continue;
            var wind = winds.computeIfAbsent(field.longValue(), weather::wind);
            if (wind.directionDegrees() == null || wind.speedKmh() == null || wind.speedKmh() <= 0) {
                missing++;
                continue;
            }
            var sector = new LinkedHashMap<String,Object>(point);
            sector.put("centerAngle", (wind.directionDegrees()+180)%360);
            sector.put("angle", 50);
            sector.put("windSpeedKmh", wind.speedKmh());
            sector.put("windDirectionDegrees", wind.directionDegrees());
            sector.put("radiusMeters", Math.round(Math.clamp(60+6*wind.speedKmh(),60,220)));
            sector.put("recommendation", "优先排查下风向邻近植株，现场复核病斑和虫情。");
            sectors.add(sector);
        }
        return Map.of("sectors", sectors,"degraded", missing>0,"missingWindCount",missing,
                "message", missing>0 ? "部分地块缺少有效风向或风速，建议实地复查。" : "扇区用于安排下风向排查。");
    }
}
