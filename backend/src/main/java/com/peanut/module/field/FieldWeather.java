package com.peanut.module.field;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.module.iot.AgronomyTelemetry;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Service
class FieldWeather {
    record Observation(String metric,double value,String source,Instant time,String condition) {}
    private record Coordinates(double lat,double lon) {}
    private record Cache(Observation value,Instant expires) {}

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

    Observation current(long id) {
        Instant now=clock.instant();
        var local=telemetry.latestWeather(id,now);
        if (local!=null) return new Observation(local.metric(),local.value(),local.source(),local.time(),"气象站");
        Coordinates center=jdbc.sql("""
                SELECT round(ST_Y(center)::numeric,5),round(ST_X(center)::numeric,5)
                FROM (SELECT ST_Centroid(geometry) AS center FROM field WHERE id=:id) f
                """).param("id",id).query((rs,n)->new Coordinates(rs.getDouble(1),rs.getDouble(2))).single();
        if (cache.size()>512) cache.entrySet().removeIf(entry->entry.getValue().expires().isBefore(now));
        return cache.compute(center,(key,previous) -> previous!=null && previous.expires().isAfter(now)
                ? previous : forecast(key,previous,now)).value();
    }

    private Cache forecast(Coordinates center,Cache previous,Instant now) {
        try {
            var result=meteo.get().uri(builder->builder.path("/v1/forecast")
                    .queryParam("latitude",center.lat()).queryParam("longitude",center.lon())
                    .queryParam("current","temperature_2m,weather_code").queryParam("timeformat","unixtime").build())
                    .retrieve().body(JsonNode.class);
            var current=result==null?null:result.path("current");
            if (current!=null && current.path("temperature_2m").isNumber() && current.path("time").canConvertToLong()) {
                return new Cache(new Observation("air_temp_c",current.path("temperature_2m").asDouble(),"open-meteo",
                        Instant.ofEpochSecond(current.path("time").asLong()),label(current.path("weather_code").asInt(-1))),
                        now.plusSeconds(600));
            }
        } catch (RestClientException unavailable) {
            // A failed upstream request is cached briefly before retrying.
        }
        var stale=previous==null?null:previous.value();
        return new Cache(stale!=null && stale.time().isAfter(now.minusSeconds(3600))
                ? new Observation(stale.metric(),stale.value(),stale.source(),stale.time(),stale.condition().endsWith(" · 缓存")?stale.condition():stale.condition()+" · 缓存") : null,
                now.plusSeconds(60));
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
