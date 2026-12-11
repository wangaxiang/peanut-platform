package com.peanut.module.field;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.common.ApiResult;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/fields/geocode")
public class FieldGeocoding {
    record Place(String label, double longitude, double latitude) {}
    private record Key(String name, double longitude, double latitude) {}
    private record Entry(List<Place> places, Instant expires) {}
    private final RestClient photon;
    private final LinkedHashMap<Key, Entry> cache = new LinkedHashMap<>(32, 0.75f, true);
    private final LookupCoalescer<Key,List<Place>> requests = new LookupCoalescer<>();
    private final RateLimit searchLimit = new RateLimit();
    private final RateLimit reverseLimit = new RateLimit();

    private static final class RateLimit {
        private Instant next=Instant.EPOCH;

        synchronized void acquire(Instant now) {
            if (next.isAfter(now)) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "地点服务查询较快，请稍后重试");
            }
            next=now.plusSeconds(1);
        }

        synchronized void cooldown() { next=Instant.now().plusSeconds(5); }
    }

    FieldGeocoding(@Value("${geocoding.photon-url:https://photon.komoot.io}") String url) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(4));
        photon = RestClient.builder().baseUrl(url).requestFactory(factory)
                .defaultHeader("User-Agent", "PeanutPlatform/1.0 (field-map)").build();
    }

    @GetMapping
    ApiResult<List<Place>> search(@RequestParam String query) {
        String name = query.strip().replaceAll("\\s+", " ");
        if (name.isEmpty() || name.length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 1–100 字的地点名称");
        }
        return ApiResult.ok(resolve(new Key(name, 0, 0), () -> photon.get().uri(uri ->
                uri.path("/api").queryParam("q", "{query}").queryParam("limit", 6)
                        .queryParam("bbox", "73,18,135,54").build(name)).retrieve().body(JsonNode.class)));
    }

    @GetMapping("/reverse")
    ApiResult<Place> reverse(@RequestParam double longitude, @RequestParam double latitude) {
        if (!valid(longitude, 180) || !valid(latitude, 90)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "经纬度超出范围");
        }
        double lon = Math.round(longitude * 100) / 100.0;
        double lat = Math.round(latitude * 100) / 100.0;
        try {
            var found = resolve(new Key(null, lon, lat), () -> photon.get().uri(uri ->
                    uri.path("/reverse").queryParam("lon", lon).queryParam("lat", lat)
                            .queryParam("limit", 1).build()).retrieve().body(JsonNode.class));
            return ApiResult.ok(found.isEmpty() ? null : found.getFirst());
        } catch (ResponseStatusException e) {
            if (e.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE && e.getStatusCode() != HttpStatus.TOO_MANY_REQUESTS) {
                throw e;
            }
            // Automatic region labels are optional. Keep map coordinates usable during an upstream outage.
            return new ApiResult<>(200, e.getReason(), null);
        }
    }

    public synchronized String cachedRegion(double longitude, double latitude) {
        var key = new Key(null, Math.round(longitude * 100) / 100.0, Math.round(latitude * 100) / 100.0);
        var hit = cache.get(key);
        return hit != null && hit.expires().isAfter(Instant.now()) && !hit.places().isEmpty()
                ? hit.places().getFirst().label() : null;
    }

    private static boolean valid(double value, double limit) {
        return Double.isFinite(value) && Math.abs(value) <= limit;
    }

    private List<Place> resolve(Key key, Supplier<JsonNode> fetch) {
        return requests.load(key,() -> {
            Instant now=Instant.now();
            synchronized (this) {
                var hit=cache.get(key);
                if (hit!=null && hit.expires().isAfter(now)) return hit.places();
            }
            RateLimit channel=key.name()==null?reverseLimit:searchLimit;
            channel.acquire(now);
            try {
                List<Place> places=readPlaces(fetch.get(),key.name()!=null);
                synchronized (this) {
                    cache.put(key,new Entry(places,now.plus(Duration.ofHours(12))));
                    if (cache.size()>1024) cache.pollFirstEntry();
                }
                return places;
            } catch (RestClientException ex) {
                channel.cooldown();
                if (ex instanceof org.springframework.web.client.HttpClientErrorException.TooManyRequests) {
                    throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"地点查询已限流，请稍后再试",ex);
                }
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"地点服务暂不可用，可输入经纬度定位",ex);
            }
        });
    }

    static List<Place> readPlaces(JsonNode body) {
        return readPlaces(body, true);
    }

    private static List<Place> readPlaces(JsonNode body, boolean includeName) {
        List<Place> places = new ArrayList<>();
        if (body == null) return places;
        for (var feature : body.path("features")) {
            var point = feature.path("geometry").path("coordinates");
            if (!point.path(0).isNumber() || !point.path(1).isNumber()) continue;
            var props = feature.path("properties");
            var names = new LinkedHashSet<String>();
            for (var key : List.of("state", "county", "city", "district", "locality")) {
                var name = props.path(key).asText("").strip();
                if (!name.isEmpty()) names.add(name);
            }
            String type = props.path("type").asText();
            String name = props.path("name").asText("").strip();
            if (!name.isEmpty() && (includeName || List.of("state", "county", "city", "district", "locality").contains(type))) {
                names.add(name);
            }
            if (!names.isEmpty()) {
                places.add(new Place(String.join(" · ", names), point.path(0).asDouble(), point.path(1).asDouble()));
            }
        }
        return List.copyOf(places);
    }
}
