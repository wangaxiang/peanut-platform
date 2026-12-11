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
    private static final Map<String,String> EVENT_NAMES = Map.ofEntries(
            Map.entry("sow","播种"), Map.entry("irrigate","灌溉"), Map.entry("fertilize","施肥"),
            Map.entry("spray","施药"), Map.entry("harvest","收获"), Map.entry("inspect","巡检"),
            Map.entry("clearing","清棵蹲苗"),Map.entry("growth_control","化控防旺长"),
            Map.entry("foliar_calcium","追钙与叶面肥"),Map.entry("mulch_weed","起垄除草覆膜"),
            Map.entry("drying","晾晒归仓"), Map.entry("other","其他农事"));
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
        result.put("地块名称", field.name());
        result.put("地块备注", present(field.remark()));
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
        var recent = end.minus(Duration.ofHours(24));
        var observed=telemetry.soil(id,recent,end,null);
        var latest=latestSoil(id,start,end,observed);
        var relative=relative(readings,capacity);
        var currentRelative=relative(observed,capacity);
        var latestRelative=relative(latest,capacity);
        result.put("近7天相对田间持水量", summary(relative,currentRelative,latestRelative,"relative_fc_pct","%FC"));
        result.put("近7天体积含水率", summary(readings,observed,latest,Agronomy.VWC_METRIC,"%VWC"));
        result.put("近7天土壤温度", summary(readings,observed,latest,"soil_temp_c","°C"));
        result.put("最新NDVI", jdbc.sql("""
                WITH observations AS (
                  SELECT p.*,coalesce(d.access_mode='simulated',false) OR coalesce(p.raw_image_path LIKE 'demo/%',false) AS simulated
                  FROM patrol_flight p LEFT JOIN patrol_device d ON d.id=p.drone_device_id
                  WHERE p.field_id=:id AND p.status='done' AND p.ndvi_stats->>'mean' IS NOT NULL
                )
                SELECT DISTINCT ON (simulated) ndvi_stats->>'mean', COALESCE(end_time,created_at),
                       ndvi_stats->>'red_pct',ndvi_stats->>'yellow_pct',ndvi_stats->>'green_pct',simulated
                FROM observations ORDER BY simulated,COALESCE(end_time,created_at) DESC,id DESC
                """).param("id", id).query((rs,n) -> Map.of("值", rs.getString(1),
                        "来源", rs.getBoolean(6)?"模拟演示飞行":"真实巡田影像","时间", present(rs.getString(2)),
                        "低长势占比%",available(rs.getObject(3)), "中长势占比%",available(rs.getObject(4)),
                        "高长势占比%",available(rs.getObject(5)))).list());
        var pests = jdbc.sql("""
                SELECT DISTINCT p.id,p.created_at,p.source,COALESCE(NULLIF(p.expert_pest_name,''),item->>'name'),
                       p.severity,p.handling_status,p.expert_status,p.is_simulated
                FROM pest_detection p LEFT JOIN LATERAL jsonb_array_elements(p.detections) AS item ON true
                WHERE p.field_id=:id AND p.created_at>=:start AND p.expert_status<>'rejected'
                  AND COALESCE(NULLIF(p.expert_pest_name,''),item->>'name') IS NOT NULL
                ORDER BY p.is_simulated,p.created_at DESC,p.id DESC LIMIT 5
                """).param("id", id).param("start", OffsetDateTime.ofInstant(start, ZoneOffset.UTC))
                .query((rs,n) -> Map.of("值", rs.getString(4), "来源", rs.getString(3), "时间", rs.getString(2),
                        "等级",rs.getString(5),"处置状态",rs.getString(6),"专家复核状态",rs.getString(7),
                        "是否模拟",rs.getBoolean(8))).list();
        result.put("近期病虫害检出", pests.isEmpty() ? "暂无" : pests);
        result.put("近7天虫情与孢子日统计", telemetry.pestDaily(id,start,end).stream().map(row -> Map.of(
                "日期",row.time().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate(),
                "指标","insect_count".equals(row.metric())?"虫情计数":"孢子计数","值",row.value(),
                "来源","simulated".equals(row.source())?"模拟数据":"真实遥测")).toList());
        var events = jdbc.sql("""
                SELECT event_type, event_date, operator, amount, unit, left(remark, 180) FROM farm_event
                WHERE field_id=:id ORDER BY event_date DESC, id DESC LIMIT 5
                """).param("id", id).query((rs, n) -> Map.of("类型", EVENT_NAMES.getOrDefault(rs.getString(1),"其他农事"), "时间", rs.getString(2),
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
        var recentFc = latestRelative.stream().filter(row -> "real".equals(row.source())&&!row.time().isBefore(recent))
                .max(Comparator.comparing(AgronomyTelemetry.Reading::time));
        Double measuredFc = recentFc.map(AgronomyTelemetry.Reading::value).orElse(null);
        var forecast = weather.daily(id, field.currentGrowthStage(), measuredFc);
        var days = forecast.days().stream().limit(3).toList();
        result.put("未来3天天气", days.isEmpty() ? "暂无" : Map.of("逐日预报", days.stream().map(day -> Map.of(
                "日期", day.date(), "现象", day.condition(), "最高温°C", available(day.highC()),
                "最低温°C", available(day.lowC()), "降水概率%", available(day.precipitationProbabilityPct()),
                "降水量mm", available(day.precipitationMm()), "最大风速km/h", available(day.maxWindKmh()))).toList(),
                "来源", current!=null && "scenario".equals(current.source()) ? "演练情景" : "Open-Meteo", "更新时间", forecast.fetchedAt(), "缓存", forecast.cached(),
                "风险提示", FieldWeather.tips(days, field.currentGrowthStage(), measuredFc)));
        return result;
    }

    private static Object available(Object value) {
        return value == null ? "暂无" : value;
    }

    private List<AgronomyTelemetry.Reading> latestSoil(long fieldId,Instant start,Instant end,
                                                       List<AgronomyTelemetry.Reading> recent) {
        var cached=jdbc.sql("""
                SELECT sample.key, (sample.value->>'value')::double precision AS reading,d.access_mode,
                       (sample.value->>'timestamp')::timestamptz AS sampled_at
                FROM patrol_device d CROSS JOIN LATERAL jsonb_each(d.latest_metrics) sample
                WHERE d.field_id=:field AND d.status<>'retired'
                  AND sample.key IN ('soil_moisture_vwc_pct','soil_temp_c') AND sample.value->>'quality'='good'
                  AND jsonb_typeof(sample.value->'value')='number'
                  AND (sample.value->>'timestamp')::timestamptz BETWEEN :start AND :end
                """).param("field",fieldId).param("start",start.atOffset(ZoneOffset.UTC)).param("end",end.atOffset(ZoneOffset.UTC))
                .query((row,index)->new AgronomyTelemetry.Reading(row.getString(1),row.getDouble(2),row.getString(3),
                        row.getObject(4,OffsetDateTime.class).toInstant())).list();
        return java.util.stream.Stream.concat(cached.stream(),recent.stream()).toList();
    }

    private static List<AgronomyTelemetry.Reading> relative(List<AgronomyTelemetry.Reading> rows,java.math.BigDecimal capacity) {
        return rows.stream().filter(row -> Agronomy.VWC_METRIC.equals(row.metric()))
                .flatMap(row -> Agronomy.relativeFc(row.metric(), row.value(), capacity == null ? null : capacity.doubleValue())
                        .stream().mapToObj(value -> new AgronomyTelemetry.Reading("relative_fc_pct", value,row.source(),row.time())))
                .toList();
    }

    private static Object summary(List<AgronomyTelemetry.Reading> rows,List<AgronomyTelemetry.Reading> recent,
                                  List<AgronomyTelemetry.Reading> latest,String metric,String unit) {
        var groups = rows.stream().filter(row -> metric.equals(row.metric()))
                .collect(Collectors.groupingBy(AgronomyTelemetry.Reading::source));
        var recentGroups=recent.stream().filter(row -> metric.equals(row.metric()))
                .collect(Collectors.groupingBy(AgronomyTelemetry.Reading::source));
        var bySource=latest.stream().filter(row -> metric.equals(row.metric()))
                .collect(Collectors.toMap(AgronomyTelemetry.Reading::source,row->row,
                        (a,b)->a.time().isAfter(b.time())?a:b));
        recentGroups.keySet().forEach(source -> groups.putIfAbsent(source,List.of()));
        bySource.keySet().forEach(source -> groups.putIfAbsent(source,List.of()));
        if (groups.isEmpty()) return "暂无";
        return groups.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
            var mean=entry.getValue().stream().mapToDouble(AgronomyTelemetry.Reading::value).average();
            var current=recentGroups.getOrDefault(entry.getKey(),List.of()).stream()
                    .sorted(Comparator.comparing(AgronomyTelemetry.Reading::time)).toList();
            var reading=bySource.get(entry.getKey());
            var stats=current.stream().mapToDouble(AgronomyTelemetry.Reading::value).summaryStatistics();
            double change=current.size()<2?0:round(current.getLast().value()-current.getFirst().value());
            return Map.of("均值",mean.isPresent()?round(mean.getAsDouble()):"暂无","单位",unit,
                    "来源","simulated".equals(entry.getKey())?"模拟数据":"真实遥测",
                    "最新读数",reading==null?"暂无":round(reading.value()),"时间",reading==null?"暂无":reading.time().toString(),
                    "近24小时",current.isEmpty()?"暂无":Map.of("均值",round(stats.getAverage()),
                            "最小值",round(stats.getMin()),"最大值",round(stats.getMax()),
                            "趋势",current.size()<2?"样本不足":change>0?"上升":change<0?"下降":"持平"));
        }).toList();
    }

    private static double round(double value) { return Math.round(value*100)/100.0; }
    private static String present(String value) { return value == null || value.isBlank() ? "暂无" : value; }
}
