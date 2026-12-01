package com.peanut.module.knowledge;

import com.peanut.module.field.Agronomy;
import com.peanut.module.field.FieldService;
import com.peanut.module.iot.AgronomyTelemetry;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class FieldQuestionContext {
    private final FieldService fields;
    private final AgronomyTelemetry telemetry;
    private final JdbcClient jdbc;
    private final Clock clock;

    FieldQuestionContext(FieldService fields, AgronomyTelemetry telemetry, JdbcClient jdbc, Clock clock) {
        this.fields = fields;
        this.telemetry = telemetry;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    Map<String, Object> load(long id) {
        var field = fields.get(id);
        var end = clock.instant();
        var start = end.minus(Duration.ofDays(7));
        var readings = telemetry.soil(id, start, end);
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("品种", Map.of("值", present(field.variety()), "来源", "地块台账",
                "时间", field.updatedAt() == null ? "暂无" : field.updatedAt().toString()));
        result.put("生育期", Map.of("值", field.currentGrowthStage(), "来源", "地块生育期推算", "时间", end.toString()));
        result.put("近7天体积含水率", summary(readings, Agronomy.VWC_METRIC, "%VWC"));
        result.put("近7天土壤温度", summary(readings, "soil_temp_c", "°C"));
        result.put("最新NDVI", jdbc.sql("""
                SELECT ndvi_stats->>'mean', COALESCE(end_time,created_at) FROM patrol_flight
                WHERE field_id=:id AND status='done' AND ndvi_stats->>'mean' IS NOT NULL
                ORDER BY COALESCE(end_time,created_at) DESC,id DESC LIMIT 1
                """).param("id", id).query((rs,n) -> (Object) Map.of("值", rs.getString(1),
                        "来源", "巡田影像", "时间", present(rs.getString(2)), "单位", "无量纲")).optional().orElse("暂无"));
        var pests = jdbc.sql("""
                SELECT created_at,source,item->>'name' FROM pest_detection
                CROSS JOIN LATERAL jsonb_array_elements(detections) AS item
                WHERE field_id=:id AND created_at>=:start AND item->>'name' IS NOT NULL
                ORDER BY created_at DESC,id DESC LIMIT 5
                """).param("id", id).param("start", OffsetDateTime.ofInstant(start, ZoneOffset.UTC))
                .query((rs,n) -> Map.of("值", rs.getString(3), "来源", rs.getString(2), "时间", rs.getString(1))).list();
        result.put("近期病虫害检出", pests.isEmpty() ? "暂无" : pests);
        return result;
    }

    private static Object summary(List<AgronomyTelemetry.Reading> rows, String metric, String unit) {
        var groups = rows.stream().filter(row -> metric.equals(row.metric()))
                .collect(Collectors.groupingBy(AgronomyTelemetry.Reading::source));
        if (groups.isEmpty()) return "暂无";
        return groups.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
            var series = entry.getValue();
            double mean = series.stream().mapToDouble(AgronomyTelemetry.Reading::value).average().orElseThrow();
            return Map.of("均值", Math.round(mean * 100) / 100.0, "单位", unit,
                    "来源", "simulated".equals(entry.getKey()) ? "模拟数据" : "真实遥测",
                    "时间", series.getLast().time().toString());
        }).toList();
    }

    private static String present(String value) { return value == null || value.isBlank() ? "暂无" : value; }
}
