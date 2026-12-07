package com.peanut.module.field;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.module.iot.AgronomyTelemetry;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Service
public class FieldWeather {
    public record Observation(String metric,double value,String source,Instant time,String condition, Double humidityPct) {}
    public record Coordinates(double lat,double lon) {}
    public record Day(LocalDate date, String condition, Double highC, Double lowC,
               Double precipitationProbabilityPct, Double precipitationMm, Double maxWindKmh) {}
    record FlightConditions(boolean available, boolean risky, List<String> reasons) {}
    public record Forecast(List<Day> days, List<String> tips, Instant fetchedAt, boolean cached, FlightConditions flight) {}
    private record Cache(Observation current, Double windKmh, Double rainMm, Double direction, List<Day> days, Instant fetchedAt, Instant expires) {}
    private static final double WIND_ADVISORY_KMH = 20;
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");

    private final AgronomyTelemetry telemetry;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final RestClient meteo;
    private final ConcurrentHashMap<Coordinates,Cache> cache=new ConcurrentHashMap<>();

    FieldWeather(AgronomyTelemetry telemetry,JdbcClient jdbc,Clock clock,
                 @Value("${weather.open-meteo-url:https://api.open-meteo.com}") String url) {
        this.telemetry=telemetry;
        this.jdbc=jdbc;
        this.clock=clock;
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        meteo=RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    public Observation current(long id) {
        Instant now=clock.instant();
        var local=telemetry.latestWeather(id,now);
        if (local!=null) return new Observation(local.metric(),local.value(),local.source(),local.time(),"气象站",stationMetric(id,now,"air_humidity_pct"));
        Cache remote=remote(id,now);
        var observation=remote.current();
        if (observation==null || observation.time().isBefore(now.minusSeconds(3600))) return null;
        return cached(remote,now) ? new Observation(observation.metric(),observation.value(),observation.source(),
                observation.time(),observation.condition()+" · 缓存",observation.humidityPct()) : observation;
    }

    private Double stationMetric(long id, Instant now, String code) {
        return jdbc.sql("""
                SELECT (sample->>'value')::double precision
                FROM patrol_device d
                CROSS JOIN LATERAL (SELECT d.latest_metrics->CAST(:code AS text) AS sample) h
                WHERE d.field_id=:id AND d.device_type='weather_station' AND d.status='active'
                  AND d.online AND d.access_mode='real' AND sample->>'quality'='good'
                  AND jsonb_typeof(sample->'value')='number'
                  AND (sample->>'timestamp')::timestamptz > :cutoff
                ORDER BY (sample->>'timestamp')::timestamptz DESC,d.id DESC LIMIT 1
                """).param("id",id).param("code",code).param("cutoff",now.minusSeconds(1800).atOffset(java.time.ZoneOffset.UTC))
                .query(Double.class).optional().orElse(null);
    }

    public Forecast daily(long id,String stage,Double relativeFcPct) {
        Instant now=clock.instant();
        Cache remote=remote(id,now);
        LocalDate today=LocalDate.ofInstant(now,ZONE);
        var days=remote.days().stream().filter(day -> day.date().isAfter(today)).limit(5).toList();
        var todayForecast=remote.days().stream().filter(day -> day.date().equals(today)).findFirst().orElse(null);
        Double stationWind=stationMetric(id,now,"wind_speed_m_s");
        boolean fresh=remote.current()!=null && remote.current().time().isAfter(now.minusSeconds(3600));
        Double measuredWind=stationWind!=null ? Double.valueOf(stationWind * 3.6) : null;
        var flight=flightConditions(todayForecast, measuredWind!=null ? measuredWind : fresh ? remote.windKmh() : null,
                fresh ? remote.rainMm() : null);
        return new Forecast(days,tips(days,stage,relativeFcPct),remote.fetchedAt(),cached(remote,now),flight);
    }

    public record SprayWindow(String status, Double windKmh, Double rainProbabilityPct, Double forecastRainMm,
                              List<String> reasons) {}

    public SprayWindow sprayWindow(long id) {
        Instant now = clock.instant();
        Cache data = remote(id, now);
        var today = data.days().stream().filter(day -> day.date().equals(LocalDate.ofInstant(now, ZONE)))
                .findFirst().orElse(null);
        Double localWind = stationMetric(id, now, "wind_speed_m_s");
        boolean fresh = data.current() != null && data.current().time().isAfter(now.minusSeconds(3600));
        Double wind = localWind != null ? Double.valueOf(localWind * 3.6) : fresh ? data.windKmh() : null;
        Double probability = today == null ? null : today.precipitationProbabilityPct();
        Double forecastRain = today == null ? null : today.precipitationMm();
        var reasons = new ArrayList<String>();
        if (wind != null && wind >= 12 || today != null && today.maxWindKmh() != null && today.maxWindKmh() >= 12) {
            reasons.add("当前或今日预报风速达到 12 km/h，重新选择低风时段。");
        }
        if (fresh && data.rainMm() != null && data.rainMm() > 0
                || probability != null && probability >= 50 || forecastRain != null && forecastRain >= 1) {
            reasons.add("当前有降水或今日降雨风险较高。");
        }
        if (!reasons.isEmpty()) return new SprayWindow("avoid", wind, probability, forecastRain, reasons);
        if (wind == null || probability == null && forecastRain == null) {
            return new SprayWindow("unknown", wind, probability, forecastRain, List.of("缺少风速或降雨预报，请复核现场条件。"));
        }
        return new SprayWindow("potential", wind, probability, forecastRain, List.of("可考虑安排作业，施药前复核现场风况和产品标签。"));
    }

    public record CaptureWeather(Observation observation, List<Day> days, Instant fetchedAt) {}

    public CaptureWeather atCapture(long id, Instant capture, boolean live) {
        Cache value = live ? remote(id, clock.instant()) : cache.get(center(id));
        if (value == null || value.fetchedAt() == null || !live && value.fetchedAt().isAfter(capture)) {
            return new CaptureWeather(null, List.of(), null);
        }
        Observation current = value.current();
        if (current != null && (current.time().isAfter(capture)
                || current.time().isBefore(capture.minusSeconds(3600)))) current = null;
        LocalDate date = LocalDate.ofInstant(capture, ZONE);
        var days = value.days().stream().filter(day -> !day.date().isBefore(date)).limit(2).toList();
        if (value.fetchedAt().isBefore(capture.minusSeconds(3600))) days = List.of();
        return new CaptureWeather(current, days, value.fetchedAt());
    }

    private boolean cached(Cache value,Instant now) {
        return value.fetchedAt()!=null && !value.fetchedAt().plusSeconds(600).isAfter(now);
    }

    public record Wind(Double directionDegrees, Double speedKmh) {}

    public Wind wind(long id) {
        Instant now = clock.instant();
        Double direction = stationMetric(id, now, "wind_direction_deg");
        Double speed = stationMetric(id, now, "wind_speed_m_s");
        if (direction != null && direction >= 0 && direction <= 360 && speed != null && speed >= 0)
            return new Wind(direction, speed*3.6);
        Cache forecast = remote(id, now);
        if (forecast.current() == null || forecast.current().time().isBefore(now.minusSeconds(3600))
                || forecast.direction() == null || forecast.direction() < 0 || forecast.direction() > 360)
            return new Wind(null, null);
        return new Wind(forecast.direction(), forecast.windKmh());
    }

    public Coordinates center(long id) {
        return jdbc.sql("""
                SELECT round(ST_Y(center)::numeric,5),round(ST_X(center)::numeric,5)
                FROM (SELECT ST_Centroid(geometry) AS center FROM field WHERE id=:id) f
                """).param("id",id).query((rs,n)->new Coordinates(rs.getDouble(1),rs.getDouble(2))).optional()
                .orElseThrow(() -> FieldService.fieldNotFound(id));
    }

    private Cache remote(long id,Instant now) {
        var center = center(id);
        if (cache.size()>512) cache.entrySet().removeIf(entry->entry.getValue().expires().isBefore(now));
        return cache.compute(center,(key,previous) -> previous!=null && previous.expires().isAfter(now)
                ? previous : forecast(key,previous,now));
    }

    private Cache forecast(Coordinates center,Cache previous,Instant now) {
        try {
            var result=meteo.get().uri(builder->builder.path("/v1/forecast")
                    .queryParam("latitude",center.lat()).queryParam("longitude",center.lon())
                    .queryParam("current","temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m,precipitation")
                    .queryParam("daily","weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum,wind_speed_10m_max")
                    .queryParam("timezone",ZONE.getId()).queryParam("forecast_days",6)
                    .queryParam("wind_speed_unit","kmh").build())
                    .retrieve().body(JsonNode.class);
            if (result!=null) {
                var current=result.path("current");
                Observation observation=current.path("temperature_2m").isNumber() && current.path("time").isTextual()
                        ? new Observation("air_temp_c",current.path("temperature_2m").asDouble(),"open-meteo",
                                LocalDateTime.parse(current.path("time").asText()).atZone(ZONE).toInstant(),
                                label(current.path("weather_code").asInt(-1)),
                                current.path("relative_humidity_2m").isNumber()
                                        ? current.path("relative_humidity_2m").asDouble() : null) : null;
                var days=days(result.path("daily"));
                if (observation!=null || !days.isEmpty()) return new Cache(observation, number(current.path("wind_speed_10m")),
                        number(current.path("precipitation")), number(current.path("wind_direction_10m")), days, now, now.plusSeconds(600));
            }
        } catch (RestClientException | java.time.format.DateTimeParseException unavailable) {
            // A failed upstream request is cached briefly before retrying.
        }
        if (previous!=null && previous.fetchedAt()!=null && previous.fetchedAt().isAfter(now.minusSeconds(21600))) {
            return new Cache(previous.current(),previous.windKmh(),previous.rainMm(),previous.direction(),previous.days(),previous.fetchedAt(),now.plusSeconds(60));
        }
        return new Cache(null,null,null,null,List.of(),null,now.plusSeconds(60));
    }

    private static List<Day> days(JsonNode daily) {
        var out=new ArrayList<Day>();
        var dates=daily.path("time");
        for(int i=0;i<dates.size();i++) {
            out.add(new Day(LocalDate.parse(dates.path(i).asText()),label(daily.path("weather_code").path(i).asInt(-1)),
                    number(daily,"temperature_2m_max",i),number(daily,"temperature_2m_min",i),
                    number(daily,"precipitation_probability_max",i),number(daily,"precipitation_sum",i),
                    number(daily,"wind_speed_10m_max",i)));
        }
        return List.copyOf(out);
    }

    private static Double number(JsonNode daily,String key,int index) {
        var value=daily.path(key).path(index);
        return number(value);
    }

    private static Double number(JsonNode value) {
        return value.isNumber()?value.asDouble():null;
    }

    static FlightConditions flightConditions(Day today, Double windKmh, Double rainMm) {
        var reasons = new ArrayList<String>();
        Double forecastWind = today == null ? null : today.maxWindKmh();
        Double probability = today == null ? null : today.precipitationProbabilityPct();
        Double forecastRain = today == null ? null : today.precipitationMm();
        boolean windy = windKmh != null && windKmh >= WIND_ADVISORY_KMH;
        if (windy || forecastWind != null && forecastWind >= WIND_ADVISORY_KMH) {
            reasons.add(windy ? "当前风速达到 20 km/h" : "今日预报最大风速达到 20 km/h");
        }
        boolean raining = rainMm != null && rainMm > 0;
        if (raining || probability != null && probability >= 60 || forecastRain != null && forecastRain >= 1) {
            reasons.add(raining ? "当前有降水" : "今日预报有降水风险");
        }
        boolean available = (windKmh != null || forecastWind != null)
                && (rainMm != null || probability != null || forecastRain != null);
        return new FlightConditions(available, !reasons.isEmpty(), List.copyOf(reasons));
    }

    public static List<String> tips(List<Day> days,String stage,Double relativeFcPct) {
        var result=new ArrayList<String>();
        boolean rainOnPreviousDay=false;
        boolean consecutiveRain=false;
        for (var day:days) {
            boolean rain=day.precipitationMm()!=null && day.precipitationMm()>=1;
            consecutiveRain|=rain&&rainOnPreviousDay;
            rainOnPreviousDay=rain;
        }
        if (consecutiveRain) result.add("收获期".equals(stage)
                ? "预报有连阴雨，避开雨天收获并及时摊晾，防范荚果霉变。"
                : "预报有连续降雨，提前检查田间排水。");
        if(days.stream().anyMatch(d->d.maxWindKmh()!=null && d.maxWindKmh()>=WIND_ADVISORY_KMH))
            result.add("预报有大风，避免在大风时段安排飞防或喷药。");
        if(days.stream().anyMatch(d->d.highC()!=null && d.highC()>=35))
            result.add(relativeFcPct!=null && relativeFcPct<60
                    ? "预报高温且当前墒情偏低，优先复核墒情并评估补水。"
                    : "预报高温，巡查植株萎蔫和墒情变化。");
        return result;
    }

    static String label(int code) {
        return switch(code) {
            case 0 -> "晴";
            case 1,2 -> "多云";
            case 3 -> "阴";
            case 45,48 -> "雾";
            case 51,53,55,56,57 -> "毛毛雨";
            case 61,63,65,66,67,80,81,82 -> "雨";
            case 71,73,75,77,85,86 -> "雪";
            case 95,96,99 -> "雷雨";
            default -> "天气预报";
        };
    }
}
