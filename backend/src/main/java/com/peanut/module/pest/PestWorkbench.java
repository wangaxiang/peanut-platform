package com.peanut.module.pest;

import static com.peanut.module.pest.PestScanService.bad;
import static com.peanut.module.pest.PestScanService.missing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.field.FarmEventRequest;
import com.peanut.module.field.FarmEventService;
import com.peanut.module.field.FarmEventType;
import com.peanut.module.field.FieldService;
import com.peanut.module.field.FieldWeather;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PestWorkbench {
    private static final String BOXES =
            "jsonb_array_elements(CASE WHEN jsonb_typeof(p.detections)='array' THEN p.detections ELSE '[]'::jsonb END)";
    private static final String PEST_TYPE = """
            CASE WHEN p.expert_pest_name IS NULL THEN b->>'type'
                WHEN p.expert_pest_name IN ('叶斑病','锈病','茎腐病','白绢病') THEN 'disease' ELSE 'insect' END
            """;
    private static final List<String> SEVERITIES = List.of("none", "low", "medium", "high");
    private static final List<String> STATUSES = List.of("pending", "confirmed", "treated", "ignored");
    private static final List<String> EXPERT = List.of("unreviewed", "agreed", "revised", "rejected");
    private static final String REVIEWED = "expert_status IN ('agreed','revised','rejected')";
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final FieldWeather weather;
    private final FieldService fieldService;
    private final FarmEventService events;
    private final PestScanService scans;
    private final Clock clock;

    record Detection(long id, long fieldId, Long flightId, String source, String imageUrl, JsonNode detections,
            String severity, String handlingStatus, boolean simulated, Integer imageWidth, Integer imageHeight,
            Double locationLat, Double locationLng, String locationSource, String expertStatus, String expertPestName,
            String expertAdvice, String expertReviewer, OffsetDateTime expertReviewedAt, Long treatedEventId,
            OffsetDateTime treatedAt, boolean alertSent, OffsetDateTime createdAt) {}
    record Filter(Long fieldId, String pestName, String pestType, String source, String handlingStatus,
            String expertStatus, Boolean includeSimulated,
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime start,
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime end, Integer page, Integer size) {}
    record Review(String status, String pestName, String severity, String advice) {}
    record Treatment(String status, boolean createFarmEvent, @Valid FarmEventRequest farmEvent) {
        Treatment {
            if (status == null) status = "treated";
        }
    }
    record Scope(String where, Map<String, Object> params) {}
    record Risk(Long fieldId, Double temperatureC, Double humidityPct, Double leafWetnessPct, Double insectCount,
            Double sporeCount, boolean rainForecast, List<String> tips) {}

    PestWorkbench(JdbcClient jdbc, ObjectMapper json, FieldWeather weather, FieldService fieldService, FarmEventService events, PestScanService scans,
            Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.weather = weather;
        this.fieldService = fieldService;
        this.events = events;
        this.scans = scans;
        this.clock = clock;
    }

    static List<Long> fields(HttpServletRequest request, Long fieldId) {
        if (fieldId == null) return AuthHttp.fields(request);
        AuthHttp.requireField(request, fieldId, false);
        return List.of(fieldId);
    }

    static Scope scope(List<Long> fields) {
        if (fields == null) return new Scope(" WHERE true ", new LinkedHashMap<>());
        if (fields.isEmpty()) return new Scope(" WHERE false ", new LinkedHashMap<>());
        var params = new LinkedHashMap<String, Object>();
        params.put("fields", fields);
        return new Scope(" WHERE field_id IN (:fields) ", params);
    }

    Map<String, Object> list(HttpServletRequest request, Filter filter) {
        Scope scope = scope(fields(request, filter.fieldId()));
        var where = new StringBuilder(scope.where());
        var params = scope.params();
        validate(filter.handlingStatus(), STATUSES);
        validate(filter.expertStatus(), EXPERT);
        validate(filter.source(), List.of("flight", "demo", "manual_upload"));
        validate(filter.pestType(), List.of("disease", "insect"));
        if (filter.start() != null && filter.end() != null && filter.start().isAfter(filter.end())) throw bad("时间范围无效");
        condition(where, params, "source=:source", "source", filter.source());
        condition(where, params, "handling_status=:status", "status", filter.handlingStatus());
        condition(where, params, "expert_status=:expert", "expert", filter.expertStatus());
        condition(where, params, "created_at>=:start", "start", filter.start());
        condition(where, params, "created_at<=:end", "end", filter.end());
        if (Boolean.FALSE.equals(filter.includeSimulated())) where.append(" AND NOT is_simulated");
        if (filter.pestName() != null || filter.pestType() != null) {
            where.append(" AND EXISTS (SELECT 1 FROM (SELECT 1) AS source LEFT JOIN LATERAL ")
                    .append(BOXES).append(" b ON true WHERE (b IS NOT NULL OR p.expert_pest_name IS NOT NULL)");
            condition(where, params, "COALESCE(p.expert_pest_name,b->>'name')=:name", "name", filter.pestName());
            condition(where, params, PEST_TYPE + "=:type", "type", filter.pestType());
            where.append(")");
        }
        int page = filter.page() == null ? 0 : filter.page();
        int size = filter.size() == null ? 20 : filter.size();
        if (page < 0 || size < 1 || size > 100) throw bad("分页参数无效");
        long total = jdbc.sql("SELECT count(*) FROM pest_detection p" + where).params(params).query(Long.class).single();
        var content = jdbc.sql("SELECT p.* FROM pest_detection p" + where + " ORDER BY created_at DESC NULLS LAST,id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size", size).param("offset", (long) page * size).query(this::row).list();
        return Map.of("content", content, "totalElements", total, "page", page, "size", size);
    }

    Detection get(HttpServletRequest request, long id, boolean write, boolean lock) {
        Detection result = jdbc.sql("SELECT * FROM pest_detection WHERE id=:id" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query(this::row).optional().orElseThrow(() -> missing("识别记录不存在"));
        AuthHttp.requireField(request, result.fieldId(), write);
        return result;
    }

    Map<String, Object> detail(HttpServletRequest request, long id) {
        Detection detection = get(request, id, false, false);
        var names = new LinkedHashSet<String>();
        if (detection.expertPestName() != null) names.add(detection.expertPestName());
        else if (detection.detections().isArray()) detection.detections().forEach(box -> {
            if (box.path("name").isTextual() && !box.path("name").asText().isBlank()) names.add(box.path("name").asText());
        });
        var advice = new ArrayList<JsonNode>();
        if (!names.isEmpty()) scans.catalog().required("labels").forEach(label -> {
            if (names.contains(label.required("name").asText())) advice.add(label);
        });
        var alerts = jdbc.sql("SELECT * FROM pest_alert_log WHERE detection_id=:id ORDER BY created_at DESC,id DESC")
                .param("id", id).query().listOfRows();
        var spray = weather.sprayWindow(detection.fieldId());
        var field = fieldService.get(detection.fieldId());
        var current = weather.current(detection.fieldId());
        var forecast = weather.daily(detection.fieldId(), field.currentGrowthStage(), null).days();
        boolean rainToday = atLeast(spray.forecastRainMm(), 1) || atLeast(spray.rainProbabilityPct(), 60);
        boolean rainTomorrow = !forecast.isEmpty() && (atLeast(forecast.getFirst().precipitationMm(), 1)
                || atLeast(forecast.getFirst().precipitationProbabilityPct(), 60));
        Double maxConfidence = null;
        for (JsonNode box : detection.detections()) {
            JsonNode value = box.path("confidence");
            if (value.isNumber() && value.asDouble() >= 0 && value.asDouble() <= 1
                    && (maxConfidence == null || value.asDouble() > maxConfidence)) maxConfidence = value.asDouble();
        }
        Double temperature = current != null && "air_temp_c".equals(current.metric()) ? current.value() : null;
        var check = PestAgronomicCheck.assess(field.currentGrowthStage(), names, maxConfidence, detection.expertStatus(),
                temperature, current == null ? null : current.humidityPct(), recentMetrics(detection.fieldId()).get("leaf_wetness_pct"),
                rainToday || rainTomorrow, rainToday && rainTomorrow);
        return Map.of("detection", detection, "advice", advice, "sprayWindow", spray, "alerts", alerts, "agronomicCheck", check);
    }

    Map<String, Object> overview(HttpServletRequest request, Long fieldId) {
        Scope scope = scope(fields(request, fieldId));
        var stats = jdbc.sql("""
                SELECT count(*) FILTER (WHERE created_at>=now()-interval '7 days'
                    AND jsonb_typeof(detections)='array' AND detections<>'[]'::jsonb) AS detected_last_7_days,
                    count(*) FILTER (WHERE handling_status IN ('pending','confirmed')
                        AND jsonb_typeof(detections)='array' AND detections<>'[]'::jsonb) AS pending_count,
                    count(*) FILTER (WHERE expert_status IN ('agreed','revised','rejected') AND NOT is_simulated) AS reviewed_real_count,
                    count(*) FILTER (WHERE expert_status IN ('agreed','revised','rejected')) AS reviewed_total_count
                FROM pest_detection
                """ + scope.where()).params(scope.params()).query().singleRow();
        var distribution = jdbc.sql("SELECT " + PEST_TYPE + " AS pest_type, count(*) AS count, "
                + "count(*) / sum(count(*)) OVER () AS fraction "
                + "FROM pest_detection p CROSS JOIN LATERAL " + BOXES + " b " + scope.where()
                + " AND handling_status<>'ignored' GROUP BY 1 ORDER BY 1").params(scope.params()).query().listOfRows();
        var alerts = jdbc.sql("SELECT * FROM pest_alert_log" + scope.where() + " ORDER BY created_at DESC,id DESC LIMIT 50")
                .params(scope.params()).query().listOfRows();
        var response = new LinkedHashMap<String, Object>();
        response.put("stats", stats);
        response.put("distribution", distribution);
        response.put("alerts", alerts);
        var spray = fieldId == null ? null : weather.sprayWindow(fieldId);
        response.put("risk", fieldId == null ? null : risk(fieldId, spray));
        response.put("sprayWindow", spray);
        return response;
    }

    private Map<String, Double> recentMetrics(long field) {
        var metrics = jdbc.sql("""
                SELECT DISTINCT ON (key) key,(sample->>'value')::double precision AS value
                FROM patrol_device d CROSS JOIN LATERAL jsonb_each(d.latest_metrics) AS m(key,sample)
                WHERE d.field_id=:field AND d.status='active' AND d.online AND d.access_mode='real'
                    AND key IN ('leaf_wetness_pct','insect_count','spore_count') AND sample->>'quality'='good'
                    AND jsonb_typeof(sample->'value')='number'
                    AND (sample->>'timestamp')::timestamptz > now()-interval '2 hours'
                ORDER BY key,(sample->>'timestamp')::timestamptz DESC,d.id DESC
                """).param("field", field).query((rs, n) -> Map.entry(rs.getString(1), rs.getDouble(2))).list();
        Map<String, Double> values = new LinkedHashMap<>();
        metrics.forEach(metric -> values.put(metric.getKey(), metric.getValue()));
        return values;
    }

    private Risk risk(long field, FieldWeather.SprayWindow spray) {
        var current = weather.current(field);
        var forecast = weather.daily(field, null, null);
        var values = recentMetrics(field);
        Double leaf = values.get("leaf_wetness_pct"), insects = values.get("insect_count"), spores = values.get("spore_count");
        Double temp = current != null && "air_temp_c".equals(current.metric()) ? current.value() : null;
        Double humidity = current == null ? null : current.humidityPct();
        boolean rain = atLeast(spray.forecastRainMm(), 1) || atLeast(spray.rainProbabilityPct(), 60)
                || forecast.days().stream().limit(2).anyMatch(d -> atLeast(d.precipitationMm(), 1)
                || atLeast(d.precipitationProbabilityPct(), 60));
        var tips = new ArrayList<String>();
        if ((atLeast(humidity, 80) || atLeast(leaf, 70) || rain) && (temp == null || temp >= 20 && temp <= 32)
                || atLeast(spores, 1)) tips.add("优先巡查叶斑病、锈病及白绢病，查看叶背和茎基。");
        if (atLeast(temp, 28) && humidity != null && humidity < 55) tips.add("炎热偏干，检查叶背红蜘蛛和嫩梢蚜虫。");
        if (atLeast(insects, 1)) tips.add("虫情设备检出昆虫，结合人工巡查确认棉铃虫等害虫。");
        return new Risk(field, temp, humidity, leaf, insects, spores, rain, tips);
    }

    private static boolean atLeast(Double value, double threshold) {
        return value != null && value >= threshold;
    }

    List<Map<String, Object>> map(HttpServletRequest request, Long fieldId, int days) {
        if (days < 1 || days > 365) throw bad("days 必须在 1 到 365 之间");
        Scope scope = scope(fields(request, fieldId));
        return jdbc.sql("""
                SELECT p.id,p.field_id,COALESCE(p.expert_pest_name,b->>'name') AS pest_name,
                """ + PEST_TYPE + """
                    AS pest_type,p.severity,p.is_simulated,p.location_source,
                    COALESCE((b #>> '{geoLocation,lat}')::double precision,p.location_lat) AS lat,
                    COALESCE((b #>> '{geoLocation,lng}')::double precision,p.location_lng) AS lng,
                    (b->>'areaMu')::double precision AS area_mu,
                    CASE WHEN jsonb_typeof(b->'confidence')='number' THEN (b->>'confidence')::double precision END AS confidence,
                    p.image_url,p.created_at
                FROM pest_detection p LEFT JOIN LATERAL (
                    SELECT item AS b FROM
                """ + BOXES + """
                     item
                    ORDER BY CASE WHEN jsonb_typeof(item->'confidence')='number'
                        THEN (item->>'confidence')::double precision END DESC NULLS LAST
                    LIMIT CASE WHEN p.expert_pest_name IS NOT NULL AND p.source<>'flight' THEN 1 END
                ) boxes ON true
                """ + scope.where() + """
                AND p.handling_status<>'ignored' AND p.expert_status<>'rejected'
                AND p.location_lat IS NOT NULL AND p.location_lng IS NOT NULL
                AND (b IS NOT NULL OR p.expert_pest_name IS NOT NULL)
                AND (p.source<>'flight' OR jsonb_typeof(b->'geoLocation')='object'
                     OR (b IS NULL AND p.expert_pest_name IS NOT NULL))
                AND p.created_at>=now()-make_interval(days=>:days)
                ORDER BY p.created_at DESC,p.id DESC
                """).params(scope.params()).param("days", days).query().listOfRows();
    }

    public List<Map<String, Object>> notifications(List<Long> fields) {
        Scope scope = scope(fields);
        return jdbc.sql("""
                SELECT id,field_id,severity,is_simulated,expert_pest_name,detections->0->>'name' AS pest_name,created_at
                FROM pest_detection
                """ + scope.where() + """
                AND (severity='high' OR alert_sent IS TRUE)
                AND handling_status IN ('pending','confirmed') AND expert_status<>'rejected'
                ORDER BY (severity='high') DESC,created_at DESC NULLS LAST,id DESC LIMIT 5
                """).params(scope.params()).query().listOfRows();
    }

    @Transactional
    public Detection review(HttpServletRequest request, long id, Review review) {
        Detection detection = get(request, id, true, true);
        required(review.status(), EXPERT.subList(1, EXPERT.size()));
        validate(review.severity(), SEVERITIES);
        if ("revised".equals(review.status()) && review.pestName() == null) throw bad("请选择改判类别");
        if (review.pestName() != null) {
            if (!"revised".equals(review.status())) throw bad("仅改判时填写病虫害名称");
            if (!PestDatasetExporter.CLASSES.contains(review.pestName())) throw bad("未知病虫害名称");
        }
        jdbc.sql("""
                UPDATE pest_detection SET expert_status=:status,expert_pest_name=:name,expert_advice=:advice,
                    expert_reviewer=:reviewer,expert_reviewed_at=now(),severity=:severity,
                    handling_status=CASE WHEN :status='rejected' THEN 'ignored'
                        WHEN expert_status='rejected' AND handling_status='ignored'
                            THEN CASE WHEN treated_at IS NOT NULL THEN 'treated' ELSE 'pending' END
                        ELSE handling_status END
                WHERE id=:id
                """).param("status", review.status()).param("name", review.pestName()).param("advice", review.advice())
                .param("reviewer", actor(request)).param("severity", review.severity() == null ? detection.severity() : review.severity())
                .param("id", id).update();
        return get(request, id, false, false);
    }

    @Transactional
    public Detection treat(HttpServletRequest request, long id, Treatment treatment) {
        Detection detection = get(request, id, true, true);
        required(treatment.status(), STATUSES.subList(1, STATUSES.size()));
        boolean treated = "treated".equals(treatment.status());
        if ("rejected".equals(detection.expertStatus())) throw bad("已判为误报，请先更新复核结果");
        if (detection.treatedAt() != null && !treated) throw bad("已处置记录不能回退");
        if ((treatment.createFarmEvent() || treatment.farmEvent() != null) && !treated) throw bad("仅处置完成时可转记农事");
        Long eventId = detection.treatedEventId();
        if ((treatment.createFarmEvent() || treatment.farmEvent() != null) && eventId == null) {
            var event = treatment.farmEvent();
            if (event != null && event.eventType() != FarmEventType.SPRAY) throw bad("仅支持施药农事");
            if (event == null) event = new FarmEventRequest(FarmEventType.SPRAY,
                    LocalDate.now(clock.withZone(ZoneId.of("Asia/Shanghai"))), actor(request), null, null, "病虫害记录 #" + id);
            eventId = events.create(detection.fieldId(), event).getId();
        }
        jdbc.sql("""
                UPDATE pest_detection SET handling_status=:status,treated_event_id=:event,
                    treated_at=CASE WHEN :treated THEN COALESCE(treated_at,now()) ELSE NULL END WHERE id=:id
                """).param("status", treatment.status()).param("event", eventId).param("treated", treated).param("id", id).update();
        return get(request, id, false, false);
    }

    @Transactional
    public String delete(HttpServletRequest request, long id) {
        Detection item = get(request, id, true, true);
        return jdbc.sql("DELETE FROM pest_detection WHERE id=:id RETURNING image_url").param("id", item.id())
                .query(String.class).single();
    }

    List<Detection> reviewedAfter(List<Long> fields, boolean includeSimulated, long after) {
        var scope = scope(fields);
        return jdbc.sql("SELECT * FROM pest_detection" + scope.where() + " AND " + REVIEWED
                + (includeSimulated ? "" : " AND NOT is_simulated") + " AND id>:after ORDER BY id LIMIT 100")
                .params(scope.params()).param("after", after).query(this::row).list();
    }

    public List<String> deleteSimulated(HttpServletRequest request, Long fieldId) {
        Scope scope = scope(fields(request, fieldId));
        return jdbc.sql("DELETE FROM pest_detection" + scope.where() + " AND is_simulated RETURNING image_url")
                .params(scope.params()).query(String.class).list();
    }

    private static String actor(HttpServletRequest request) {
        var user = AuthHttp.user(request);
        return user == null ? "local" : user.username().substring(0, Math.min(50, user.username().length()));
    }

    private static void condition(StringBuilder where, Map<String, Object> params, String sql, String key, Object value) {
        if (value != null) {
            where.append(" AND ").append(sql);
            params.put(key, value);
        }
    }

    private static void required(String value, List<String> choices) {
        if (value == null) throw bad("请选择状态");
        validate(value, choices);
    }

    private static void validate(String value, List<String> choices) {
        if (value != null && !choices.contains(value)) throw bad("不支持的筛选值或状态");
    }

    private Detection row(ResultSet rs, int n) throws SQLException {
        JsonNode boxes;
        try {
            boxes = json.readTree(rs.getString("detections"));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new DataRetrievalFailureException("Invalid detection JSON", e);
        }
        return new Detection(rs.getLong("id"), rs.getLong("field_id"), rs.getObject("flight_id", Long.class),
                rs.getString("source"), rs.getString("image_url"), boxes, rs.getString("severity"),
                rs.getString("handling_status"), rs.getBoolean("is_simulated"), rs.getObject("image_width", Integer.class),
                rs.getObject("image_height", Integer.class), rs.getObject("location_lat", Double.class),
                rs.getObject("location_lng", Double.class), rs.getString("location_source"), rs.getString("expert_status"),
                rs.getString("expert_pest_name"), rs.getString("expert_advice"), rs.getString("expert_reviewer"),
                rs.getObject("expert_reviewed_at", OffsetDateTime.class), rs.getObject("treated_event_id", Long.class),
                rs.getObject("treated_at", OffsetDateTime.class), rs.getBoolean("alert_sent"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
