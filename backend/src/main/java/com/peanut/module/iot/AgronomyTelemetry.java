package com.peanut.module.iot;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class AgronomyTelemetry {
    private final IotInflux influx;
    private final JdbcClient jdbc;

    AgronomyTelemetry(IotInflux influx, JdbcClient jdbc) {
        this.influx = influx;
        this.jdbc = jdbc;
    }

    public record Reading(String metric, double value, String source, Instant time) {}

    public List<Reading> soil(long fieldId, Instant start, Instant end) {
        return soil(fieldId,start,end,"1h");
    }

    public List<Reading> soil(long fieldId, Instant start, Instant end, String interval) {
        return read(fieldId, List.of("soil_moisture_vwc_pct", "soil_temp_c"), null, start, end, interval)
                .stream().map(row -> new Reading(row.metric(), row.value(), row.source(), row.time())).toList();
    }

    public Double gdd(long fieldId, LocalDate sow, LocalDate today, ZoneId zone) {
        var days = weather(fieldId, sow.atStartOfDay(zone).toInstant(), today.atStartOfDay(zone).toInstant(), "1h").stream()
                .collect(Collectors.groupingBy(row -> row.time().atZone(zone).toLocalDate(),
                        Collectors.averagingDouble(IotInflux.Row::value)));
        return accumulatedGdd(days,sow,today);
    }

    public Map<Long, Double> gddBatch(Map<Long, LocalDate> sowDates, LocalDate today, ZoneId zone) {
        if (sowDates.isEmpty()) return Map.of();
        var registered = jdbc.sql("""
                SELECT DISTINCT field_id FROM patrol_device
                WHERE field_id IN (:ids) AND device_type='weather_station' AND access_mode='real' AND status='active'
                """).param("ids", sowDates.keySet()).query(Long.class).list();
        if (registered.isEmpty()) return Map.of();
        var earliest = registered.stream().map(sowDates::get).min(LocalDate::compareTo).orElseThrow();
        try {
            var daily = influx.weatherHistory(registered, earliest.atStartOfDay(zone).toInstant(),
                            today.atStartOfDay(zone).toInstant()).stream()
                    .filter(row -> "good".equals(row.quality())
                            && !row.time().atZone(zone).toLocalDate().isBefore(sowDates.get(row.fieldId())))
                    .collect(Collectors.groupingBy(IotInflux.Row::fieldId,
                            Collectors.groupingBy(row -> row.time().atZone(zone).toLocalDate(),
                                    Collectors.averagingDouble(IotInflux.Row::value))));
            Map<Long, Double> result = new HashMap<>();
            daily.forEach((id, days) -> {
                Double value=accumulatedGdd(days,sowDates.get(id),today);
                if (value!=null) result.put(id,value);
            });
            return result;
        } catch (ResponseStatusException error) {
            if (error.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE) throw error;
            return Map.of();
        }
    }

    static Double accumulatedGdd(Map<LocalDate,Double> daily, LocalDate sow, LocalDate today) {
        long expected=ChronoUnit.DAYS.between(sow,today);
        if (expected<=0) return null;
        var measured=new java.util.TreeMap<LocalDate,Double>();
        daily.forEach((date,value) -> {
            if (!date.isBefore(sow) && date.isBefore(today) && value!=null && Double.isFinite(value)) {
                measured.put(date,value);
            }
        });
        if (measured.size()*100L<expected*85L) return null;
        double total=0;
        for (var date=sow; date.isBefore(today); date=date.plusDays(1)) {
            Double value=measured.get(date);
            if (value==null) {
                var before=measured.lowerEntry(date);
                var after=measured.higherEntry(date);
                if (before==null) value=after.getValue();
                else if (after==null) value=before.getValue();
                else {
                    double fraction=(double)ChronoUnit.DAYS.between(before.getKey(),date)
                            /ChronoUnit.DAYS.between(before.getKey(),after.getKey());
                    value=before.getValue()+fraction*(after.getValue()-before.getValue());
                }
            }
            total+=Math.max(0,value-12);
        }
        return total;
    }

    public Reading latestWeather(long id, Instant now) {
        boolean online = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM patrol_device WHERE field_id=:id
                    AND device_type='weather_station' AND access_mode='real' AND status='active' AND online)
                """).param("id",id).query(Boolean.class).single();
        if (!online) return null;
        var rows = weather(id, now.minus(30, ChronoUnit.MINUTES), now, null);
        if (rows.isEmpty()) return null;
        var row = rows.getLast();
        return new Reading(row.metric(), row.value(), row.source(), row.time());
    }

    private List<IotInflux.Row> weather(long id, Instant from, Instant to, String interval) {
        boolean registered = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM patrol_device
                WHERE field_id=:id AND device_type='weather_station' AND access_mode='real' AND status='active')
                """).param("id", id).query(Boolean.class).single();
        if (!registered) return List.of();
        try {
            return influx.weatherHistory(id, from, to, interval).stream().filter(row -> "good".equals(row.quality())).toList();
        } catch (ResponseStatusException error) {
            if (error.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE) throw error;
            return List.of();
        }
    }

    public List<Reading> pestDaily(long field, Instant start, Instant end) {
        var ids = jdbc.sql("""
                SELECT d.id FROM patrol_device d JOIN iot_device_type t ON t.code=d.device_type
                WHERE d.field_id=:field AND d.access_mode='real' AND t.category='pest_monitor'
                """).param("field", field).query(Long.class).list();
        if (ids.isEmpty()) return List.of();
        record Key(long device, String metric, LocalDate day) {}
        var peaks = new HashMap<Key, IotInflux.Row>();
        try {
            for (var row : influx.history(ids, field, List.of("insect_count", "spore_count"), "real", start, end, "1h")) {
                if (!"good".equals(row.quality()) || row.value() == null || row.value() < 0) continue;
                var key = new Key(row.deviceId(), row.metric(), row.time().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate());
                peaks.merge(key, row, (a,b) -> a.value() >= b.value() ? a : b);
            }
        } catch (ResponseStatusException failure) {
            if (failure.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE) throw failure;
        }
        return peaks.values().stream().map(row -> new Reading(row.metric(), row.value(), row.source(), row.time())).toList();
    }

    public Map<String, Reading> captureMetrics(long field, List<String> metrics, Instant capturedAt) {
        var rows = read(field, metrics, "real", capturedAt.minus(180, ChronoUnit.MINUTES), capturedAt, null);
        var readings = new HashMap<String, Reading>();
        for (var row : rows) {
            if (row.value() == null || row.time().isAfter(capturedAt)) continue;
            var current = readings.get(row.metric());
            if (current == null || row.time().isAfter(current.time())) {
                readings.put(row.metric(), new Reading(row.metric(), row.value(), row.source(), row.time()));
            }
        }
        return readings;
    }

    private List<IotInflux.Row> read(long fieldId, List<String> metrics, String source, Instant start, Instant end,
                                    String interval) {
        try {
            return influx.fieldHistory(fieldId, metrics, source, start, end, interval).stream()
                    .filter(row -> "good".equals(row.quality())).toList();
        } catch (ResponseStatusException error) {
            if (error.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE) throw error;
            return List.of();
        }
    }
}
