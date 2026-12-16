package com.peanut.module.knowledge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import com.peanut.module.field.Agronomy;
import com.peanut.module.field.DemoScenarioService;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.peanut.module.field.FieldVO;
import com.peanut.module.field.FieldService;
import com.peanut.module.field.FieldWeather;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class GrowthReportService {
    private final NamedParameterJdbcTemplate jdbc;
    private final FieldService fields;
    private final GrowthReportSensors sensors;
    private final GrowthReportRenderer renderer;
    private final GrowthReportStorage storage;
    private final ZoneId zone;
    private final Clock clock;
    private final FieldWeather weather;
    private final DemoScenarioService scenarios;

    GrowthReportService(NamedParameterJdbcTemplate jdbc, FieldService fields, GrowthReportSensors sensors,
            GrowthReportRenderer renderer, GrowthReportStorage storage, Clock clock, FieldWeather weather, DemoScenarioService scenarios,
            @Value("${growth-report.zone}") String zone) {
        this.jdbc = jdbc;
        this.fields = fields;
        this.sensors = sensors;
        this.renderer = renderer;
        this.storage = storage;
        this.clock = clock;
        this.weather = weather;
        this.scenarios = scenarios;
        this.zone = ZoneId.of(zone);
    }

    List<Long> activeFields(LocalDate date) {
        return jdbc.queryForList("""
                SELECT field.id FROM field WHERE field.sow_date <= :date
                  AND NOT EXISTS (
                    SELECT 1 FROM farm_event WHERE farm_event.field_id = field.id AND event_type = 'harvest'
                      AND event_date >= field.sow_date AND event_date <= :date
                  )
                ORDER BY field.id
                """, Map.of("date", date), Long.class);
    }

    public Report generate(long fieldId, LocalDate date) throws IOException {
        try {
            return scenarios.live(() -> {
                try {
                    return generateLive(fieldId,date);
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            });
        } catch (UncheckedIOException error) {
            throw error.getCause();
        }
    }

    private Report generateLive(long fieldId, LocalDate date) throws IOException {
        FieldVO field = fields.get(fieldId);
        LocalDate start = date.minusDays(6);
        var from = start.atStartOfDay(zone).toInstant();
        var midnight = date.plusDays(1).atStartOfDay(zone).toInstant();
        var now = clock.instant();
        var to = midnight.isBefore(now) ? midnight : now;
        var readings = sensors.weeklyAverages(fieldId, from, to);
        var averages = readings.getOrDefault("real",Map.of());
        var simulated = readings.getOrDefault("simulated",Map.of());
        List<Activity> events = jdbc.query("""
                SELECT event_type, event_date, amount, unit, remark FROM farm_event
                WHERE field_id = :fieldId AND event_date >= :start AND event_date <= :end
                ORDER BY event_date DESC, id DESC
                """, Map.of("fieldId", fieldId, "start", start, "end", date),
                (row, index) -> new Activity(row.getObject("event_date", LocalDate.class), eventType(row.getString("event_type")),
                        row.getBigDecimal("amount") == null ? "—" : row.getBigDecimal("amount").stripTrailingZeros().toPlainString()
                                + " " + java.util.Objects.toString(row.getString("unit"), ""),
                        java.util.Objects.toString(row.getString("remark"), "")));
        long alerts = jdbc.queryForObject("""
                SELECT count(*) FROM pest_detection
                WHERE field_id = :fieldId AND alert_sent IS TRUE AND NOT is_simulated AND expert_status<>'rejected'
                  AND created_at >= :start AND created_at < :end
                """, Map.of("fieldId", fieldId, "start", from.atOffset(java.time.ZoneOffset.UTC),
                "end", to.atOffset(ZoneOffset.UTC)), Long.class);
        long openAlerts = jdbc.queryForObject("""
                SELECT count(*) FROM iot_alert WHERE field_id = :fieldId AND source='real' AND status IN ('active', 'acknowledged')
                """, Map.of("fieldId", fieldId), Long.class);
        Double ndvi = jdbc.query("""
                SELECT (p.ndvi_stats->>'mean')::double precision FROM patrol_flight p
                LEFT JOIN patrol_device d ON d.id=p.drone_device_id
                WHERE p.field_id = :fieldId AND p.status = 'done' AND jsonb_typeof(p.ndvi_stats->'mean') = 'number'
                  AND d.access_mode IS DISTINCT FROM 'simulated' AND coalesce(p.raw_image_path,'') NOT LIKE 'demo/%'
                  AND COALESCE(p.end_time,p.created_at) < :end
                ORDER BY COALESCE(p.end_time,p.created_at) DESC, p.id DESC LIMIT 1
                """, Map.of("fieldId", fieldId, "end", to.atOffset(ZoneOffset.UTC)),
                (rs, row) -> rs.getDouble(1)).stream().findFirst().orElse(null);
        var capacity = field.fieldCapacityVwc();
        var fc = Agronomy.relativeFc(Agronomy.VWC_METRIC, averages.get(Agronomy.VWC_METRIC),
                capacity == null ? null : capacity.doubleValue());
        var forecast=date.equals(LocalDate.now(clock.withZone(zone)))
                ? weather.daily(fieldId,field.currentGrowthStage(),null).days().stream().limit(3).toList() : List.of();
        String advice=fc.isEmpty()?"核对田间含水量与持水量基准后再安排灌溉。":
                "根据当前生育期复核田间墒情。周平均 "+fcValue(fc.getAsDouble(),field.currentGrowthStage())+"，灌排前复测近期读数。";

        String key = "reports/" + fieldId + "/" + date + ".pdf";
        String url = "/api/reports/growth/" + fieldId + "/pdf?date=" + date;
        byte[] bytes = renderer.render(Map.ofEntries(
                Map.entry("field", field), Map.entry("start", start), Map.entry("end", date),
                Map.entry("generated", date), Map.entry("events", events), Map.entry("alerts", alerts),
                Map.entry("openAlerts", openAlerts),
                Map.entry("ndvi", ndvi == null ? "暂无数据" : String.format(Locale.ROOT, "%.2f", ndvi)),
                Map.entry("relativeFc", fc.isEmpty() ? "暂无数据" : fcValue(fc.getAsDouble(),field.currentGrowthStage())),
                Map.entry("temp", sensorValue(averages.get("soil_temp_c"), "℃")),
                Map.entry("moisture", sensorValue(averages.get(Agronomy.VWC_METRIC), "%VWC")),
                Map.entry("simulation",simulated.isEmpty()?"": "平均地温 "+sensorValue(simulated.get("soil_temp_c"),"℃")
                        +"，平均墒情 "+sensorValue(simulated.get(Agronomy.VWC_METRIC),"%VWC")),
                Map.entry("forecast",forecast),Map.entry("advice",advice)));
        storage.save(key, bytes);
        jdbc.update("""
                INSERT INTO growth_report (field_id, report_date, storage_key, pdf_url)
                VALUES (:fieldId, :date, :key, :url)
                ON CONFLICT (field_id, report_date) DO UPDATE SET storage_key = EXCLUDED.storage_key,
                    pdf_url = EXCLUDED.pdf_url, created_at = NOW()
                """, Map.of("fieldId", fieldId, "date", date, "key", key, "url", url));
        return new Report(fieldId, date, url);
    }

    List<Report> history(long fieldId) {
        fields.get(fieldId);
        return jdbc.query("""
                SELECT report_date,pdf_url FROM growth_report WHERE field_id=:id ORDER BY report_date DESC LIMIT 52
                """,Map.of("id",fieldId),(row,index)->new Report(fieldId,row.getObject(1,LocalDate.class),row.getString(2)));
    }

    byte[] download(long fieldId, LocalDate date) throws IOException {
        try {
            String key = jdbc.queryForObject("""
                    SELECT storage_key FROM growth_report WHERE field_id = :fieldId AND report_date = :date
                    """, Map.of("fieldId", fieldId, "date", date), String.class);
            return storage.read(key);
        } catch (EmptyResultDataAccessException | NoSuchFileException error) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "生长报告不存在");
        }
    }

    private static String fcValue(double value,String stage) {
        return sensorValue(value, "%FC") + " · " + Agronomy.moistureRange(stage).status(value);
    }

    private static String sensorValue(Double value, String unit) {
        return value == null || !Double.isFinite(value) ? "暂无数据" : String.format(Locale.ROOT, "%.1f %s", value, unit);
    }

    private static String eventType(String type) {
        return switch (type) {
            case "sow" -> "播种";
            case "fertilize" -> "施肥";
            case "spray" -> "打药";
            case "harvest" -> "收获";
            case "irrigate" -> "灌溉";
            case "inspect" -> "巡检";
            case "clearing" -> "清棵蹲苗";
            case "growth_control" -> "化控防旺长";
            case "foliar_calcium" -> "追钙与叶面肥";
            case "mulch_weed" -> "起垄除草覆膜";
            case "drying" -> "晾晒归仓";
            default -> type;
        };
    }

    public record Report(long fieldId, LocalDate reportDate, String pdfUrl) {
    }

    public record Activity(LocalDate date, String type, String amount, String remark) {
    }
}
