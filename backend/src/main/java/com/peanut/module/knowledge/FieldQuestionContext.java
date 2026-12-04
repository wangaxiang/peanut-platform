package com.peanut.module.knowledge;

import com.peanut.module.field.Agronomy;
import com.peanut.module.field.FieldService;
import com.peanut.module.field.FieldWeather;
import com.peanut.module.field.FieldGeocoding;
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
    private final FieldWeather weather;
    private final FieldGeocoding geocoding;

    FieldQuestionContext(FieldService fields, AgronomyTelemetry telemetry, JdbcClient jdbc, Clock clock,
                         FieldWeather weather, FieldGeocoding geocoding) {
        this.fields = fields;
        this.telemetry = telemetry;
        this.jdbc = jdbc;
        this.clock = clock;
        this.weather = weather;
        this.geocoding = geocoding;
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
        result.put("播种日期", Map.of("值", available(field.sowDate()), "来源", "地块台账"));
        result.put("播后天数", Map.of("值", available(field.daysAfterSow()), "单位", "天",
                "说明", "负值表示计划播种，绝对值为距播期天数"));
        result.put("面积", Map.of("值", field.areaMu(), "单位", "亩", "来源", "地块台账"));
        var capacity = field.fieldCapacityVwc();
        result.put("土壤类型", Map.of("值", present(field.soilType()), "来源", "地块台账"));
        result.put("田间持水量", Map.of("值", capacity == null ? "暂无" : capacity,
                "单位", "%VWC", "来源", "地块台账"));
        var relative = readings.stream().filter(row -> Agronomy.VWC_METRIC.equals(row.metric()))
                .flatMap(row -> Agronomy.relativeFc(row.metric(), row.value(), capacity == null ? null : capacity.doubleValue())
                        .stream().mapToObj(value -> new AgronomyTelemetry.Reading("relative_fc_pct", value, row.source(), row.time())))
                .toList();
        result.put("近7天相对田间持水量", summary(relative, "relative_fc_pct", "%FC"));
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
        var events = jdbc.sql("""
                SELECT event_type, event_date, operator, amount, unit, left(remark, 180) FROM farm_event
                WHERE field_id=:id ORDER BY event_date DESC, id DESC LIMIT 5
                """).param("id", id).query((rs, n) -> Map.of("类型", rs.getString(1), "时间", rs.getString(2),
                        "操作人", present(rs.getString(3)), "用量", present(rs.getString(4)),
                        "单位", present(rs.getString(5)), "备注", present(rs.getString(6)))).list();
        result.put("最近农事记录", Map.of("来源", "农事台账", "记录", events.isEmpty() ? "暂无" : events));
        var alerts = jdbc.sql("""
                SELECT title, severity, status, source, last_triggered_at, count(*) OVER ()
                FROM iot_alert WHERE field_id=:id AND status IN ('active','acknowledged')
                ORDER BY last_triggered_at DESC, id DESC LIMIT 5
                """).param("id", id).query((rs, n) -> Map.of("标题", rs.getString(1), "等级", rs.getString(2),
                        "状态", rs.getString(3), "来源", "simulated".equals(rs.getString(4)) ? "模拟数据" : "设备告警",
                        "时间", rs.getString(5), "总数", rs.getLong(6))).list();
        result.put("未解决设备告警", alerts.isEmpty() ? "暂无" : alerts);
        var position = weather.center(id);
        result.put("位置", Map.of("中心经度", position.lon(), "中心纬度", position.lat(),
                "所属区域", present(geocoding.cachedRegion(position.lon(), position.lat())), "坐标系", "WGS84"));
        var current = weather.current(id);
        result.put("实时天气", current == null ? "暂无" : Map.of("气温", current.value(), "气温单位", "°C",
                "相对湿度", available(current.humidityPct()), "湿度单位", "%RH", "现象", current.condition(),
                "来源", current.source(), "观测时间", current.time()));
        var recentFc = relative.stream().filter(row -> !"simulated".equals(row.source())).reduce((previous, last) -> last);
        Double measuredFc = recentFc.map(AgronomyTelemetry.Reading::value).orElse(null);
        var forecast = weather.daily(id, field.currentGrowthStage(), measuredFc);
        var days = forecast.days().stream().limit(3).toList();
        result.put("未来3天天气", days.isEmpty() ? "暂无" : Map.of("逐日预报", days.stream().map(day -> Map.of(
                "日期", day.date(), "现象", day.condition(), "最高温°C", available(day.highC()),
                "最低温°C", available(day.lowC()), "降水概率%", available(day.precipitationProbabilityPct()),
                "降水量mm", available(day.precipitationMm()), "最大风速km/h", available(day.maxWindKmh()))).toList(),
                "来源", "Open-Meteo", "更新时间", forecast.fetchedAt(), "缓存", forecast.cached(),
                "风险提示", FieldWeather.tips(days, field.currentGrowthStage(), measuredFc)));
        return result;
    }

    private static Object available(Object value) {
        return value == null ? "暂无" : value;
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
