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
        return read(fieldId, List.of("soil_moisture_vwc_pct", "soil_temp_c"), null, start, end, "1h")
                .stream().map(row -> new Reading(row.metric(), row.value(), row.source(), row.time())).toList();
    }

    public Double gdd(long fieldId, LocalDate sow, LocalDate today, ZoneId zone) {
        var days = weather(fieldId, sow.atStartOfDay(zone).toInstant(), today.atStartOfDay(zone).toInstant(), "1h").stream()
                .collect(Collectors.groupingBy(row -> row.time().atZone(zone).toLocalDate(),
                        Collectors.averagingDouble(IotInflux.Row::value)));
        if (days.isEmpty() || days.size() != ChronoUnit.DAYS.between(sow, today)) return null;
        return days.values().stream().mapToDouble(temperature -> Math.max(0, temperature - 12)).sum();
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
                if (days.size() == ChronoUnit.DAYS.between(sowDates.get(id), today)) {
                    result.put(id, days.values().stream().mapToDouble(temp -> Math.max(0, temp - 12)).sum());
                }
            });
            return result;
        } catch (ResponseStatusException error) {
            if (error.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE) throw error;
            return Map.of();
        }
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
