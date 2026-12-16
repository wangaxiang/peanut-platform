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
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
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
    public record FlightConditions(boolean available, boolean risky, List<String> reasons) {}
    public record Forecast(List<Day> days, List<String> tips, Instant fetchedAt, boolean cached,
                           FlightConditions flight, SprayWindow spray) {}
    record Hour(LocalDateTime time, int code, Double temp, Double probability, Double rain, Double wind) {}
    private record Cache(Observation current, Double windKmh, Double rainMm, Double direction, List<Day> days,
                         List<Hour> hours, Instant fetchedAt, Instant expires) {}
    private static final Logger LOG = LoggerFactory.getLogger(FieldWeather.class);
    private static final double FLIGHT_WIND_KMH = 20;
    private static final double SPRAY_WIND_KMH = 12;
    private static final ZoneId ZONE= Agronomy.ZONE;

    private final AgronomyTelemetry telemetry;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final RestClient meteo;
    private final DemoScenarioService scenarios;
    private final ConcurrentHashMap<Coordinates,Cache> cache=new ConcurrentHashMap<>();
    private final LookupCoalescer<Coordinates,Cache> requests=new LookupCoalescer<>();

    FieldWeather(AgronomyTelemetry telemetry,JdbcClient jdbc,Clock clock,String url) {
        this(telemetry,jdbc,clock,url,new DemoScenarioService(clock));
    }

    @Autowired
    FieldWeather(AgronomyTelemetry telemetry,JdbcClient jdbc,Clock clock,
                 @Value("${weather.open-meteo-url:https://api.open-meteo.com}") String url,DemoScenarioService scenarios) {
        this.scenarios=scenarios;
        this.telemetry=telemetry;
        this.jdbc=jdbc;
        this.clock=clock;
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(12));
        meteo=RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    public Observation current(long id) {
        var scene=scenarios.snapshot();
        if (scene!=DemoScenarioService.Scenario.LIVE) {
            return new Observation("air_temp_c",scene.air,"scenario",scenarios.time(scene),scene.condition,scene.humidity);
        }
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

    public record StationWeather(Double windMs, Double rainfallMm) {}

    public StationWeather stationWeather(long id) {
        var scene=scenarios.snapshot();
        if (scene!=DemoScenarioService.Scenario.LIVE) return new StationWeather(scene.wind/3.6,scene.rain);
        Instant now=clock.instant();
        var localRain=stationMetric(id,now,"rainfall_mm");
        var remote=remote(id,now);
        return new StationWeather(stationMetric(id,now,"wind_speed_m_s"),
                localRain!=null ? localRain : fresh(remote,now) ? remote.rainMm() : null);
    }

    public Forecast daily(long id,String stage,Double relativeFcPct) {
        var scene=scenarios.snapshot();
        if (scene!=DemoScenarioService.Scenario.LIVE) {
            var days=scenarios.days(scene);
            var today=days.getFirst();
            return new Forecast(days,tips(days,scene.stage,scene.fc),scenarios.time(scene),false,
                    flightConditions(today,scene.wind,scene.rain),assessSpray(today,scene.wind,scene.rain));
        }
        Instant now=clock.instant();
        Cache remote=remote(id,now);
        LocalDate today=LocalDate.ofInstant(now,ZONE);
        Day remaining=remainingToday(remote.hours(),LocalDateTime.ofInstant(now,ZONE));
        var display=new ArrayList<Day>();
        if (remaining!=null) display.add(remaining);
        remote.days().stream().filter(day -> day.date().isAfter(today)).limit(3-display.size()).forEach(display::add);
        var days=List.copyOf(display);
        var todayForecast = remaining==null ? dailyToday(remote,today) : remaining;
        var wind = currentWind(id,now,remote);
        var rain = fresh(remote,now) ? remote.rainMm() : null;
        return new Forecast(days,tips(days,stage,relativeFcPct),remote.fetchedAt(),cached(remote,now),
                flightConditions(todayForecast,wind,rain),assessSpray(todayForecast,wind,rain));
    }

    List<Day> radarDays(long id) {
        var scene=scenarios.snapshot();
        if (scene!=DemoScenarioService.Scenario.LIVE) return scenarios.days(scene);
        return remote(id,clock.instant()).days();
    }

    public boolean dryNext12Hours(long id) {
        var scene=scenarios.snapshot();
        if (scene!=DemoScenarioService.Scenario.LIVE) return scene.rain==0 && scene.probability<50;
        var instant=clock.instant();
        var data=remote(id,instant);
        if (!fresh(data,instant)) return false;
        var now=LocalDateTime.ofInstant(instant,ZONE);
        var hours=data.hours().stream().filter(h->h.time().isAfter(now) && !h.time().isAfter(now.plusHours(12))).toList();
        return hours.size()==12 && hours.stream().allMatch(h->h.rain()!=null && h.rain()==0
                && h.probability()!=null && h.probability()<50);
    }

    public Double precipitationMm48h(long id) {
        var scene = scenarios.snapshot();
        if (scene != DemoScenarioService.Scenario.LIVE)
            return scenarios.days(scene).stream().limit(2).mapToDouble(Day::precipitationMm).sum();
        Instant instant = clock.instant();
        var now = LocalDateTime.ofInstant(instant, ZONE);
        var hours = remote(id, instant).hours().stream()
                .filter(h -> h.time().isAfter(now) && !h.time().isAfter(now.plusHours(48))).toList();
        var rain = values(hours, Hour::rain).summaryStatistics();
        return rain.getCount() == 48 || rain.getSum() >= 10 ? rain.getSum() : null;
    }

    public Double maxPrecipitationProbability48h(long id) {
        var scene=scenarios.snapshot();
        if (scene!=DemoScenarioService.Scenario.LIVE) return scene.probability;
        Instant now=clock.instant();
        return maxPrecipitationProbability48h(remote(id,now).hours(),LocalDateTime.ofInstant(now,ZONE));
    }

    public boolean hasCurrentRainOutlook(long id) {
        var instant=clock.instant();
        var data=remote(id,instant);
        if (data.fetchedAt()==null || data.fetchedAt().isBefore(instant.minusSeconds(600))) return false;
        var now=LocalDateTime.ofInstant(instant,ZONE);
        var hours=data.hours().stream().filter(h->h.time().isAfter(now) && !h.time().isAfter(now.plusHours(48))).toList();
        return hours.size()==48 && hours.stream().map(Hour::time).distinct().count()==48
                && hours.stream().allMatch(h->h.probability()!=null && h.probability()>=0 && h.probability()<=100
                        && h.rain()!=null && Double.isFinite(h.rain()) && h.rain()>=0);
    }

    static Double maxPrecipitationProbability48h(List<Hour> hours,LocalDateTime now) {
        LocalDateTime end=now.plusHours(48);
        return values(hours.stream().filter(hour -> hour.time().isAfter(now) && !hour.time().isAfter(end)).toList(),
                Hour::probability).filter(value -> value>=0 && value<=100).max().stream().boxed().findFirst().orElse(null);
    }

    public record SprayWindow(String status, Double windKmh, Double rainProbabilityPct, Double forecastRainMm,
                              List<String> reasons) {}

    public SprayWindow sprayWindow(long id) {
        var scene=scenarios.snapshot();
        if (scene!=DemoScenarioService.Scenario.LIVE) {
            return assessSpray(scenarios.days(scene).getFirst(),scene.wind,scene.rain);
        }
        Instant now = clock.instant();
        Cache data = remote(id, now);
        var remaining=remainingToday(data.hours(),LocalDateTime.ofInstant(now,ZONE));
        var today=remaining==null ? dailyToday(data,LocalDate.ofInstant(now,ZONE)) : remaining;
        return assessSpray(today,currentWind(id,now,data),fresh(data,now)?data.rainMm():null);
    }

    private static Day dailyToday(Cache data,LocalDate today) {
        return data.days().stream().filter(day -> day.date().equals(today)).findFirst().orElse(null);
    }

    private static boolean fresh(Cache data,Instant now) {
        return data.current()!=null && data.current().time().isAfter(now.minusSeconds(3600));
    }

    private Double currentWind(long id,Instant now,Cache data) {
        Double localWind = stationMetric(id, now, "wind_speed_m_s");
        return localWind!=null ? Double.valueOf(localWind*3.6) : fresh(data,now)?data.windKmh():null;
    }

    static SprayWindow assessSpray(Day today,Double wind,Double rain) {
        Double probability = today == null ? null : today.precipitationProbabilityPct();
        Double forecastRain = today == null ? null : today.precipitationMm();
        var reasons = new ArrayList<String>();
        Double forecastWind=today==null?null:today.maxWindKmh();
        if (atLeast(wind,SPRAY_WIND_KMH) || atLeast(forecastWind,SPRAY_WIND_KMH)) {
            reasons.add("当前或今日预报风速达到 12 km/h，重新选择低风时段。");
        }
        if (rain != null && rain > 0
                || probability != null && probability >= 50 || forecastRain != null && forecastRain >= 1) {
            reasons.add("当前有降水或今日降雨风险较高。");
        }
        if (!reasons.isEmpty()) return new SprayWindow("avoid", wind, probability, forecastRain, reasons);
        if ((wind == null && forecastWind == null) || (rain == null && probability == null && forecastRain == null)) {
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
        var scene=scenarios.snapshot();
        if (scene!=DemoScenarioService.Scenario.LIVE) return new Wind(null,scene.wind);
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
        var key = center(id);
        return requests.load(key,() -> {
            var previous=cache.get(key);
            if (previous!=null && previous.expires().isAfter(now)) return previous;
            Cache result=forecast(key,previous,now);
            if (cache.size()>512) cache.entrySet().removeIf(entry->entry.getValue().expires().isBefore(now));
            cache.put(key,result);
            return result;
        });
    }

    private Cache forecast(Coordinates center,Cache previous,Instant now) {
        try {
            var result=meteo.get().uri(builder->builder.path("/v1/forecast")
                    .queryParam("latitude",center.lat()).queryParam("longitude",center.lon())
                    .queryParam("current","temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m,precipitation")
                    .queryParam("hourly","weather_code,temperature_2m,precipitation_probability,precipitation,wind_speed_10m")
                    .queryParam("daily","weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum,wind_speed_10m_max")
                    .queryParam("timezone",ZONE.getId()).queryParam("forecast_days",7)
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
                        number(current.path("precipitation")), number(current.path("wind_direction_10m")), days,
                        hours(result.path("hourly")), now, now.plusSeconds(600));
            }
        } catch (RestClientException | java.time.format.DateTimeParseException unavailable) {
            LOG.warn("Open-Meteo forecast fetch failed for ({}, {}): {}", center.lat(), center.lon(), unavailable.getMessage());
        }
        if (previous!=null && previous.fetchedAt()!=null && previous.fetchedAt().isAfter(now.minusSeconds(21600))) {
            return new Cache(previous.current(),previous.windKmh(),previous.rainMm(),previous.direction(),
                    previous.days(),previous.hours(),previous.fetchedAt(),now.plusSeconds(60));
        }
        return new Cache(null,null,null,null,List.of(),List.of(),null,now.plusSeconds(15));
    }

    private static List<Hour> hours(JsonNode hourly) {
        var hours=new ArrayList<Hour>();
        var times=hourly.path("time");
        for(int i=0;i<times.size();i++) {
            hours.add(new Hour(LocalDateTime.parse(times.path(i).asText()),hourly.path("weather_code").path(i).asInt(-1),
                    number(hourly,"temperature_2m",i),number(hourly,"precipitation_probability",i),
                    number(hourly,"precipitation",i),number(hourly,"wind_speed_10m",i)));
        }
        return List.copyOf(hours);
    }

    static Day remainingToday(List<Hour> hours,LocalDateTime now) {
        var remaining=hours.stream().filter(hour -> hour.time().isAfter(now)
                && hour.time().toLocalDate().equals(now.toLocalDate())).toList();
        if (remaining.isEmpty()) return null;
        var temperatures=values(remaining,Hour::temp).summaryStatistics();
        var rain=values(remaining,Hour::rain).summaryStatistics();
        int code=remaining.stream().mapToInt(Hour::code).max().orElse(-1);
        return new Day(now.toLocalDate(),label(code),
                temperatures.getCount()==0?null:temperatures.getMax(),
                temperatures.getCount()==0?null:temperatures.getMin(),
                values(remaining,Hour::probability).max().stream().boxed().findFirst().orElse(null),
                rain.getCount()==0?null:rain.getSum(),
                values(remaining,Hour::wind).max().stream().boxed().findFirst().orElse(null));
    }

    private static java.util.stream.DoubleStream values(List<Hour> hours,Function<Hour,Double> select) {
        return hours.stream().map(select).filter(java.util.Objects::nonNull).mapToDouble(Double::doubleValue);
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
        boolean windy = atLeast(windKmh,FLIGHT_WIND_KMH);
        if (windy || atLeast(forecastWind,FLIGHT_WIND_KMH)) {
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
        if(days.stream().anyMatch(d->atLeast(d.maxWindKmh(),FLIGHT_WIND_KMH)))
            result.add("预报风速达到 20 km/h，避开大风时段进行无人机飞防。");
        if(days.stream().anyMatch(d->atLeast(d.maxWindKmh(),SPRAY_WIND_KMH)))
            result.add("预报风速达到 12 km/h，施药请另选低风时段。");
        if(days.stream().anyMatch(d->atLeast(d.precipitationMm(),50)))
            result.add("预报单日降雨达到 50 mm，提前疏通排水沟，防范积水涝害。");
        if (List.of("未播种","播种期","出苗期","苗期").stream().anyMatch(value->value.equals(stage))
                && days.stream().anyMatch(d->d.lowC()!=null && d.lowC()<12))
            result.add("预报最低气温低于 12°C，播种前复核地温，已播地块防范低温烂种和烂苗。");
        if(days.stream().anyMatch(d->d.highC()!=null && d.highC()>=35))
            result.add(relativeFcPct!=null && relativeFcPct<Agronomy.moistureRange(stage).min()
                    ? "预报高温且当前墒情偏低，优先复核墒情并评估补水。"
                    : "预报高温，巡查植株萎蔫和墒情变化。");
        return result;
    }

    private static boolean atLeast(Double value,double limit) {
        return value!=null && value>=limit;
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
