package com.peanut.module.iot;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class AgronomyTelemetry {
    private final IotInflux influx;

    AgronomyTelemetry(IotInflux influx) {
        this.influx = influx;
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

    public Reading latestWeather(long id, Instant now) {
        var rows = weather(id, now.minus(30, ChronoUnit.MINUTES), now, null);
        if (rows.isEmpty()) return null;
        var row = rows.getLast();
        return new Reading(row.metric(), row.value(), row.source(), row.time());
    }

    private List<IotInflux.Row> weather(long id, Instant from, Instant to, String interval) {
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
