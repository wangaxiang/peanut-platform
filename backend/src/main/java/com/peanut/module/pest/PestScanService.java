package com.peanut.module.pest;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.module.auth.AuthHttp;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PestScanService {
    private static final Logger LOG = LoggerFactory.getLogger(PestScanService.class);
    static final String IMAGE_URL = "/api/pest/images/";
    private final JdbcClient jdbc;
    private final PestAlertService alerts;
    private final TransactionTemplate transaction;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), task -> new Thread(task, "pest-patrol-scan"));
    private final Path root;
    private final RestClient ai;

    record Point(double lat, double lng, String source) {}
    record Flight(long id, long field, String path, String status, int red, int nir) {}

    PestScanService(JdbcClient jdbc, PestAlertService alerts, TransactionTemplate transaction,
            @Value("${patrol.image-directory}") String directory,
            @Value("${ai-service.base-url}") String aiUrl) {
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.transaction = transaction;
        root = Path.of(directory).toAbsolutePath().normalize().resolve("pest");
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build());
        factory.setReadTimeout(Duration.ofMinutes(4));
        ai = RestClient.builder().baseUrl(aiUrl).requestFactory(factory).build();
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    JsonNode catalog() {
        return aiCall(ai.get().uri("/pest/model-status"));
    }

    long upload(long field, MultipartFile file, Double lat, Double lng) throws IOException {
        if (file.isEmpty()) throw bad("请选择图片");
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("file", file.getResource());
        JsonNode result = detect(form);
        if (result.required("simulated").asBoolean()) return saveDemo(field, result, manualPoint(lat, lng), "manual_upload");
        Point exif = point(result.path("exifGps"), "exif_gps");
        String ext = result.required("imageFormat").asText();
        if (!ext.matches("jpg|png|webp")) throw new IllegalStateException("Unexpected AI image format");
        Path path = Files.createDirectories(root.resolve("uploads")).resolve(UUID.randomUUID() + "." + ext);
        return saveFile(field, null, null, "manual_upload", path, result,
                exif == null ? manualPoint(lat, lng) : exif, file);
    }

    long demo(long field, String sample, boolean placeOnField) throws IOException {
        if (sample == null || sample.isBlank()) throw bad("请选择演示样本");
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("demo_sample", sample);
        Point location = placeOnField ? jdbc.sql("""
                SELECT ST_Y(point), ST_X(point) FROM (SELECT ST_PointOnSurface(geometry) AS point FROM field WHERE id=:id) p
                """).param("id", field).query((rs, n) -> new Point(rs.getDouble(1), rs.getDouble(2), "manual_pick"))
                .optional().orElseThrow(() -> missing("地块不存在")) : null;
        return saveDemo(field, detect(form), location, "demo");
    }

    private long saveDemo(long field, JsonNode result, Point location, String source) throws IOException {
        if (!result.required("simulated").asBoolean()) throw new IllegalStateException("Expected simulated image");
        Path path = Files.createDirectories(root.resolve("uploads")).resolve(UUID.randomUUID() + ".png");
        return saveFile(field, null, null, source, path, result, location, null);
    }

    private JsonNode detect(LinkedMultiValueMap<String, Object> form) {
        return aiCall(ai.post().uri("/pest/detect").contentType(MediaType.MULTIPART_FORM_DATA).body(form));
    }

    private JsonNode aiCall(RestClient.RequestHeadersSpec<?> request) {
        try {
            return java.util.Objects.requireNonNull(request.retrieve().body(JsonNode.class));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 503 && e.getResponseBodyAsString().contains("MODEL_NOT_CONFIGURED")) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MODEL_NOT_CONFIGURED", e);
            }
            if (e.getStatusCode().is4xxClientError()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "AI 无法读取请求中的图片或样本", e);
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "病虫害视觉服务处理失败", e);
        } catch (RestClientException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "病虫害视觉服务暂不可用", e);
        }
    }

    long scanFlight(HttpServletRequest request, long id) throws IOException {
        Flight flight = flight(id);
        AuthHttp.requireField(request, flight.field(), true);
        return scanFlight(flight);
    }

    public void afterNdvi(long id, String path) {
        try {
            executor.execute(() -> {
                try {
                    Flight flight = flight(id);
                    if ("done".equals(flight.status()) && path.equals(flight.path())) scanFlight(flight);
                } catch (Exception failure) {
                    LOG.info("Patrol pest scan skipped flightId={} reason={}", id, failure.toString());
                }
            });
        } catch (RuntimeException failure) {
            LOG.warn("Patrol pest scan could not be scheduled flightId={}", id, failure);
        }
    }

    private Flight flight(long id) {
        return jdbc.sql("""
                SELECT p.field_id,p.status,p.raw_image_path,d.capabilities->>'redBand',d.capabilities->>'nirBand'
                FROM patrol_flight p LEFT JOIN patrol_device d ON d.id=p.drone_device_id WHERE p.id=:id
                """).param("id", id).query((rs, n) -> new Flight(id, rs.getLong(1), rs.getString(3), rs.getString(2),
                        band(rs.getString(4), 3), band(rs.getString(5), 4)))
                .optional().orElseThrow(() -> missing("巡田飞行不存在"));
    }

    private static int band(String value, int standard) {
        return value == null ? standard : Integer.parseInt(value);
    }

    private long scanFlight(Flight flight) throws IOException {
        if (!"done".equals(flight.status()) || flight.path() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "巡田影像尚未处理完成");
        }
        boolean demo = flight.path().startsWith("demo/");
        JsonNode result = aiCall(ai.post().uri("/pest/detect-geotiff").body(Map.of(
                "tif_path", flight.path(), "red_band", demo ? 3 : flight.red(), "nir_band", demo ? 4 : flight.nir())));
        String name = result.required("previewFile").asText();
        if (!name.matches("[0-9a-f]{32}\\.png")) throw new IllegalStateException("Unexpected AI preview filename");
        Path path = root.resolve("previews").resolve(name);
        Point location = StreamSupport.stream(result.required("detections").spliterator(), false)
                .map(box -> point(box.path("geoLocation"), "flight_geotiff")).filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        return saveFile(flight.field(), flight.id(), flight.path(), "flight", path, result, location, null);
    }

    private long saveFile(long field, Long flight, String rawPath, String source, Path path, JsonNode result,
            Point point, MultipartFile upload) throws IOException {
        boolean stored = false;
        try {
            if (upload != null) upload.transferTo(path);
            if (!"flight".equals(source) && upload == null) {
                Files.write(path, Base64.getDecoder().decode(result.required("imageBase64").asText()));
            }
            if (!Files.isRegularFile(path)) throw new IOException("Missing shared image");
            long id = transaction.execute(status -> {
                if (flight != null) {
                    jdbc.sql("SELECT id FROM patrol_flight WHERE id=:id AND status='done' AND raw_image_path=:path FOR SHARE")
                            .param("id", flight).param("path", rawPath).query(Long.class).optional()
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "巡田影像已更换"));
                }
                JsonNode boxes = result.required("detections");
                double ratio = StreamSupport.stream(boxes.spliterator(), false)
                        .mapToDouble(box -> box.required("areaRatio").asDouble()).sum();
                String severity = boxes.isEmpty() ? "none" : ratio >= 0.20 ? "high" : ratio >= 0.05 ? "medium" : "low";
                boolean simulated = result.required("simulated").asBoolean();
                long detection = jdbc.sql("""
                        INSERT INTO pest_detection(field_id,flight_id,source,image_url,detections,severity,is_simulated,
                            image_width,image_height,location_lng,location_lat,location_source)
                        VALUES (:field,:flight,:source,:image,CAST(:boxes AS jsonb),:severity,:simulated,
                            :width,:height,:lng,:lat,:location) RETURNING id
                        """).param("field", field).param("flight", flight).param("source", source)
                        .param("image", IMAGE_URL + path.getFileName()).param("boxes", boxes.toString())
                        .param("severity", severity).param("simulated", simulated).param("width", result.required("width").asInt())
                        .param("height", result.required("height").asInt()).param("lng", point == null ? null : point.lng())
                        .param("lat", point == null ? null : point.lat()).param("location", point == null ? null : point.source())
                        .query(Long.class).single();
                alerts.record(field, detection, boxes, severity, simulated);
                return detection;
            });
            stored = true;
            return id;
        } finally {
            if (!stored) Files.deleteIfExists(path);
        }
    }

    Path image(String name) throws IOException {
        if (!name.matches("(?:[0-9a-f]{32}|[0-9a-f-]{36})\\.(?:png|jpg|webp)")) throw missing("图片不存在");
        Path realRoot = root.toRealPath();
        for (String folder : new String[]{"uploads", "previews"}) {
            Path path = root.resolve(folder).resolve(name);
            if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && path.toRealPath().startsWith(realRoot.resolve(folder))) return path;
        }
        throw missing("图片不存在");
    }

    static Point manualPoint(Double lat, Double lng) {
        if (lat == null && lng == null) return null;
        if (lat == null || lng == null || !valid(lat, lng)) throw bad("请选择合法经纬度");
        return new Point(lat, lng, "manual_pick");
    }

    private static Point point(JsonNode node, String source) {
        if (!node.path("lat").isNumber() || !node.path("lng").isNumber()) return null;
        double lat = node.get("lat").asDouble(), lng = node.get("lng").asDouble();
        return valid(lat, lng) ? new Point(lat, lng, source) : null;
    }

    private static boolean valid(double lat, double lng) {
        return lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180;
    }

    static ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    static ResponseStatusException missing(String reason) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, reason);
    }
}
