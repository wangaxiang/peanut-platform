package com.peanut.module.pest;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.module.agent.AgentAutonomyService;
import org.springframework.context.ApplicationEventPublisher;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.peanut.module.auth.AuthHttp;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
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
    private final ApplicationEventPublisher autonomyEvents;
    private final TransactionTemplate transaction;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), task -> new Thread(task, "pest-patrol-scan"));
    private final Path root;
    private final RestClient ai;
    private final PestCaptureEnvironment environment;
    private final PestFusionService fusion;
    private final PestPriorityService priorities;
    private final Clock clock;

    record Point(double lat, double lng, String source) {}
    record Flight(long id, long field, String path, String status, int red, int nir, Long device, Instant capture) {}

    PestScanService(JdbcClient jdbc, PestAlertService alerts, TransactionTemplate transaction,
            PestCaptureEnvironment environment, PestFusionService fusion, Clock clock, PestPriorityService priorities,
            ApplicationEventPublisher autonomyEvents,
            @Value("${patrol.image-directory}") String directory,
            @Value("${ai-service.base-url}") String aiUrl) {
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.autonomyEvents = autonomyEvents;
        this.transaction = transaction;
        this.environment = environment;
        this.fusion = fusion;
        this.priorities = priorities;
        this.clock = clock;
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

    public long upload(long field, MultipartFile file, Double lat, Double lng, Instant capturedAt, Long device) throws IOException {
        return upload(field, file, lat, lng, capturedAt, device, "auto");
    }

    long upload(long field, MultipartFile file, Double lat, Double lng, Instant capturedAt, Long device,
            String slicingMode) throws IOException {
        if (!java.util.Set.of("auto", "adaptive", "fixed_sahi", "standard").contains(slicingMode))
            throw bad("不支持的精检策略");
        if (file.isEmpty()) throw bad("请选择图片");
        String source = device == null ? "manual_upload" : "iot_trap";
        if (device != null) trapDevice(field, device);
        Instant received = clock.instant();
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("file", file.getResource());
        form.add("slicing_mode", slicingMode);
        JsonNode result = detect(form);
        Instant embedded = null;
        if (capturedAt == null && result.path("capturedAt").isTextual()) {
            try {
                Instant time = OffsetDateTime.parse(result.get("capturedAt").asText()).toInstant();
                if (!time.isAfter(received)) embedded = time;
            } catch (java.time.format.DateTimeParseException invalid) {
                LOG.debug("Invalid EXIF capture time for field {}", field);
            }
        }
        var snapshot = embedded == null ? snapshot(field, capturedAt, received)
                : environment.snapshot(field, new PestCaptureEnvironment.Capture(embedded, "exif", false));
        if (result.required("simulated").asBoolean()) return saveDemo(field, result, manualPoint(lat, lng), source, snapshot, device);
        Point exif = point(result.path("exifGps"), "exif_gps");
        String ext = result.required("imageFormat").asText();
        if (!ext.matches("jpg|png|webp")) throw new IllegalStateException("Unexpected AI image format");
        Path path = Files.createDirectories(root.resolve("uploads")).resolve(UUID.randomUUID() + "." + ext);
        return saveFile(field, null, null, source, path, result,
                exif == null ? manualPoint(lat, lng) : exif, file, snapshot, device);
    }

    long demo(long field, String sample, boolean placeOnField) throws IOException {
        if (sample == null || sample.isBlank()) throw bad("请选择演示样本");
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("demo_sample", sample);
        Point location = placeOnField ? jdbc.sql("""
                SELECT ST_Y(point), ST_X(point) FROM (SELECT ST_PointOnSurface(geometry) AS point FROM field WHERE id=:id) p
                """).param("id", field).query((rs, n) -> new Point(rs.getDouble(1), rs.getDouble(2), "manual_pick"))
                .optional().orElseThrow(() -> missing("地块不存在")) : null;
        var snapshot = snapshot(field, null, clock.instant());
        return saveDemo(field, detect(form), location, "demo", snapshot, null);
    }

    private ObjectNode snapshot(long field, Instant capturedAt, Instant now) {
        if (capturedAt != null && capturedAt.isAfter(now)) throw bad("拍摄时刻不能晚于当前时间");
        return environment.snapshot(field, new PestCaptureEnvironment.Capture(
                capturedAt == null ? now : capturedAt, capturedAt == null ? "request_received" : "provided",
                capturedAt == null));
    }

    long video(long field, MultipartFile file, Double lat, Double lng, Instant capturedAt) throws IOException {
        if (file.getOriginalFilename() == null || !file.getOriginalFilename().toLowerCase(java.util.Locale.ROOT).matches(".*\\.(mp4|mov|webm)"))
            throw bad("视频格式须为 MP4、MOV 或 WebM");
        if (file.isEmpty() || file.getSize() > 50L * 1024 * 1024) throw bad("请选择 50 MB 以内的视频");
        var capture = snapshot(field, capturedAt, clock.instant());
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("file", file.getResource());
        JsonNode result = aiCall(ai.post().uri("/pest/detect-video").contentType(MediaType.MULTIPART_FORM_DATA).body(form));
        Path path = Files.createDirectories(root.resolve("uploads")).resolve(UUID.randomUUID() + ".jpg");
        return saveFile(field, null, null, "video_patrol", path, result, manualPoint(lat, lng), null, capture, null);
    }

    long snapshotDevice(long field, long device, String demoSample) throws IOException {
        var sensor = trapDevice(field, device);
        Point position = sensor.lat() != null && sensor.lng() != null && valid(sensor.lat(), sensor.lng())
                ? new Point(sensor.lat(), sensor.lng(), "manual_pick") : null;
        Instant now = clock.instant();
        var form = new LinkedMultiValueMap<String, Object>();
        if (demoSample != null && !demoSample.isBlank()) {
            form.add("demo_sample", demoSample);
            return saveDemo(field, detect(form), position, "iot_trap", snapshot(field, null, now), device);
        }
        Path inbox = root.getParent().resolve("iot-snapshots");
        Path source = java.util.stream.Stream.of("jpg", "png", "webp")
                .map(ext -> inbox.resolve(device + "." + ext))
                .filter(path -> Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                .max(java.util.Comparator.comparing(path -> path.toFile().lastModified()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "设备尚未同步抓拍图片"));
        if (Files.isSymbolicLink(inbox) || !source.toRealPath().startsWith(inbox.toRealPath())
                || Files.size(source) > 50L * 1024 * 1024) throw bad("设备抓拍文件无效");
        Path incoming = Files.createTempFile(Files.createDirectories(root.resolve("uploads")), "capture-", ".tmp");
        try {
            Files.copy(source, incoming, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Instant received = Files.getLastModifiedTime(source).toInstant();
            form.add("file", new org.springframework.core.io.PathResource(incoming) {
                @Override public String getFilename() { return source.getFileName().toString(); }
            });
            JsonNode result = detect(form);
            var snapshot = snapshot(field, received.isAfter(now) ? null : received, now);
            snapshot.put("captureTimeSource", received.isAfter(now) ? "request_received" : "device_file_timestamp");
            if (result.required("simulated").asBoolean())
                return saveDemo(field, result, position, "iot_trap", snapshot, device);
            String ext = result.required("imageFormat").asText();
            if (!ext.matches("jpg|png|webp")) throw new IllegalStateException("Unexpected AI snapshot format");
            Path stored = root.resolve("uploads").resolve(UUID.randomUUID()+"."+ext);
            Files.move(incoming, stored);
            return saveFile(field, null, null, "iot_trap", stored, result, position, null, snapshot, device);
        } finally {
            Files.deleteIfExists(incoming);
        }
    }

    private record Device(Double lat, Double lng) {}

    private Device trapDevice(long field, long device) {
        return jdbc.sql("""
                SELECT d.latitude::double precision,d.longitude::double precision
                FROM patrol_device d JOIN iot_device_type t ON d.device_type=t.code
                WHERE d.id=:id AND d.field_id=:field AND d.status='active'
                  AND (t.category IN ('pest_monitor','camera') OR d.device_type IN ('camera','field_camera'))
                FOR SHARE OF d
                """).param("id", device).param("field", field)
                .query((rs,n) -> new Device(rs.getObject(1, Double.class), rs.getObject(2, Double.class)))
                .optional().orElseThrow(() -> missing("该地块的虫情或相机设备不存在"));
    }

    private long saveDemo(long field, JsonNode result, Point location, String source, ObjectNode snapshot, Long device)
            throws IOException {
        if (!result.required("simulated").asBoolean()) throw new IllegalStateException("Expected simulated image");
        Path path = Files.createDirectories(root.resolve("uploads")).resolve(UUID.randomUUID() + ".png");
        return saveFile(field, null, null, source, path, result, location, null, snapshot, device);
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
                SELECT p.field_id,p.status,p.raw_image_path,d.capabilities->>'redBand',d.capabilities->>'nirBand',
                    p.drone_device_id,COALESCE(p.end_time,p.start_time,p.created_at)
                FROM patrol_flight p LEFT JOIN patrol_device d ON d.id=p.drone_device_id WHERE p.id=:id
                """).param("id", id).query((rs, n) -> new Flight(id, rs.getLong(1), rs.getString(3), rs.getString(2),
                        band(rs.getString(4), 3), band(rs.getString(5), 4), rs.getObject(6, Long.class),
                        rs.getObject(7, OffsetDateTime.class) == null ? null : rs.getObject(7, OffsetDateTime.class).toInstant()))
                .optional().orElseThrow(() -> missing("巡田飞行不存在"));
    }

    private static int band(String value, int standard) {
        if (value == null) return standard;
        try {
            int band = Integer.parseInt(value.strip());
            return band > 0 ? band : standard;
        } catch (NumberFormatException invalid) {
            return standard;
        }
    }

    private long scanFlight(Flight flight) throws IOException {
        if (!"done".equals(flight.status()) || flight.path() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "巡田影像尚未处理完成");
        }
        boolean demo = flight.path().startsWith("demo/");
        Instant at = flight.capture() == null ? clock.instant() : flight.capture();
        var snapshot = environment.snapshot(flight.field(), new PestCaptureEnvironment.Capture(
                at, flight.capture() == null ? "request_received" : "flight_record", false));
        JsonNode result = aiCall(ai.post().uri("/pest/detect-geotiff").body(Map.of(
                "tif_path", flight.path(), "red_band", demo ? 3 : flight.red(), "nir_band", demo ? 4 : flight.nir())));
        String name = result.required("previewFile").asText();
        if (!name.matches("[0-9a-f]{32}\\.png")) throw new IllegalStateException("Unexpected AI preview filename");
        Path path = root.resolve("previews").resolve(name);
        Point location = StreamSupport.stream(result.required("detections").spliterator(), false)
                .map(box -> point(box.path("geoLocation"), "flight_geotiff")).filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        return saveFile(flight.field(), flight.id(), flight.path(), "flight", path, result, location, null, snapshot, flight.device());
    }

    private long saveFile(long field, Long flight, String rawPath, String source, Path path, JsonNode result,
            Point point, MultipartFile upload, ObjectNode snapshot, Long device) throws IOException {
        boolean stored = false;
        try {
            if (upload != null) upload.transferTo(path);
            if (!"flight".equals(source) && upload == null && result.hasNonNull("imageBase64")) {
                Files.write(path, Base64.getDecoder().decode(result.required("imageBase64").asText()));
            }
            if (!Files.isRegularFile(path)) throw new IOException("Missing shared image");
            JsonNode boxes = result.required("detections");
            JsonNode suspected = result.path("suspectedDetections").isArray()
                    ? result.path("suspectedDetections") : JsonNodeFactory.instance.arrayNode();
            JsonNode rescore = fusion.rescore(boxes, suspected, snapshot);
            var uncertainty = result.path("uncertainty");
            var videoSummary = JsonNodeFactory.instance.objectNode();
            if ("video_patrol".equals(source)) {
                for (String key : new String[]{"durationSec", "sampledFrames", "affectedFrames", "infectionRate",
                        "classSummary", "keyFrames"}) {
                    if (result.has(key)) videoSummary.set(key, result.get(key));
                }
            }
            var priority = priorities.score(field, result.required("simulated").asBoolean(), source, boxes, suspected, rescore,
                    PestFusionService.number(uncertainty, "marginUncertainty"), PestFusionService.number(uncertainty, "ttaDisagreement"));
            long id = transaction.execute(status -> {
                if (device != null && "iot_trap".equals(source)) trapDevice(field, device);
                if (flight != null) {
                    jdbc.sql("SELECT id FROM patrol_flight WHERE id=:id AND status='done' AND raw_image_path=:path FOR SHARE")
                            .param("id", flight).param("path", rawPath).query(Long.class).optional()
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "巡田影像已更换"));
                }
                double ratio = StreamSupport.stream(boxes.spliterator(), false)
                        .mapToDouble(box -> box.required("areaRatio").asDouble()).sum();
                String severity = boxes.isEmpty() ? "none" : ratio >= 0.20 ? "high" : ratio >= 0.05 ? "medium" : "low";
                boolean simulated = result.required("simulated").asBoolean();
                long detection = jdbc.sql("""
                        INSERT INTO pest_detection(field_id,flight_id,source,image_url,detections,severity,is_simulated,
                            image_width,image_height,location_lng,location_lat,location_source,device_id,
                            inference_engine,inference_ms,slicing_mode,slicing_tiles,suspected_detections,video_summary,
                            ndvi_stress_zones,image_phash,uncertainty_score,tta_disagreement,env_snapshot,fusion_result,priority_score,priority_reasons)
                        VALUES (:field,:flight,:source,:image,CAST(:boxes AS jsonb),:severity,:simulated,
                            :width,:height,:lng,:lat,:location,:device,:engine,:ms,:mode,:tiles,CAST(:suspected AS jsonb),
                            CAST(:video AS jsonb),CAST(:zones AS jsonb),:phash,:uncertainty,:tta,
                            CAST(:snapshot AS jsonb),CAST(:fusion AS jsonb),:priority,CAST(:reasons AS jsonb)) RETURNING id
                        """).param("field", field).param("flight", flight).param("source", source)
                        .param("image", IMAGE_URL + path.getFileName()).param("boxes", boxes.toString())
                        .param("severity", severity).param("simulated", simulated).param("width", result.required("width").asInt())
                        .param("height", result.required("height").asInt()).param("lng", point == null ? null : point.lng())
                        .param("lat", point == null ? null : point.lat()).param("location", point == null ? null : point.source())
                        .param("device", device).param("engine", result.path("engine").textValue())
                        .param("ms", rounded(result.path("inferenceMs"))).param("mode", result.path("slicingMode").textValue())
                        .param("tiles", rounded(result.path("tileCount"))).param("suspected", suspected.toString())
                        .param("video", videoSummary.isEmpty() ? null : videoSummary.toString())
                        .param("zones", result.path("ndviStressZones").isArray() ? result.path("ndviStressZones").toString() : null)
                        .param("phash", uncertainty.path("imagePhash").textValue())
                        .param("uncertainty", PestFusionService.number(uncertainty, "marginUncertainty"))
                        .param("tta", PestFusionService.number(uncertainty, "ttaDisagreement"))
                        .param("snapshot", snapshot.toString()).param("fusion", rescore.toString())
                        .param("priority", priority.value()).param("reasons", JsonNodeFactory.instance.arrayNode()
                                .addAll(priority.reasons().stream().map(JsonNodeFactory.instance::textNode).toList()).toString())
                        .query(Long.class).single();
                alerts.record(field, detection, boxes, severity, simulated);
                if (!simulated && ("medium".equals(severity) || "high".equals(severity))) {
                    autonomyEvents.publishEvent(new AgentAutonomyService.Signal(field,AgentAutonomyService.EventKind.PEST_DETECTION,detection));
                }
                return detection;
            });
            stored = true;
            return id;
        } finally {
            if (!stored) Files.deleteIfExists(path);
        }
    }

    private static Integer rounded(JsonNode value) {
        return value.isNumber() ? Math.toIntExact(Math.round(value.asDouble())) : null;
    }

    byte[] heatmap(PestWorkbench.Detection item) throws IOException {
        Path dir = Files.createDirectories(root.resolve("heatmaps"));
        Path cache = dir.resolve(item.id()+".png");
        if (Files.isRegularFile(cache, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return Files.readAllBytes(cache);
        if (item.imageUrl() == null || !item.imageUrl().startsWith(IMAGE_URL)) throw missing("识别原图不存在");
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("file", new org.springframework.core.io.PathResource(image(item.imageUrl().substring(IMAGE_URL.length()))));
        if (item.simulated()) form.add("reference_boxes", item.detections().toString());
        byte[] body;
        try {
            body = ai.post().uri("/pest/explain").contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(form).retrieve().body(byte[].class);
        } catch (RestClientException unavailable) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "视觉热力图服务不可用", unavailable);
        }
        if (body == null || body.length < 8 || !java.util.Arrays.equals(java.util.Arrays.copyOf(body, 8),
                new byte[]{(byte)137,80,78,71,13,10,26,10}))
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 未返回有效 PNG");
        Path temporary = Files.createTempFile(dir, "heatmap-", ".tmp");
        try {
            Files.write(temporary, body);
            Files.move(temporary, cache, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return body;
    }

    void deleteHeatmap(long id) throws IOException {
        Files.deleteIfExists(root.resolve("heatmaps").resolve(id+".png"));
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
