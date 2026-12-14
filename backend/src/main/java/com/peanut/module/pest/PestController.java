package com.peanut.module.pest;

import com.peanut.common.ApiResult;
import com.peanut.module.auth.AuthHttp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.PathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("/api/pest")
class PestController {
    private static final Logger LOG = LoggerFactory.getLogger(PestController.class);
    private final PestScanService scans;
    private final PestWorkbench workbench;
    private final JdbcClient jdbc;
    private final PestDatasetExporter dataset;
    private final PestPriorityService priorities;
    private final com.peanut.module.auth.AuthService auth;

    record Snapshot(long fieldId, long deviceId, String demoSample) {}

    record Demo(long fieldId, String demoSample, boolean placeOnField) {}

    PestController(PestScanService scans, PestWorkbench workbench, JdbcClient jdbc, PestDatasetExporter dataset, PestPriorityService priorities, com.peanut.module.auth.AuthService auth) {
        this.scans = scans;
        this.workbench = workbench;
        this.jdbc = jdbc;
        this.dataset = dataset;
        this.priorities = priorities;
        this.auth = auth;
    }

    @GetMapping("/dataset/export")
    ResponseEntity<StreamingResponseBody> export(HttpServletRequest request,
            @RequestParam(defaultValue = "false") boolean includeSimulated) {
        var user = AuthHttp.user(request);
        if (auth.enabled() && (user == null || !"ADMIN".equals(user.role()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可导出训练数据");
        }
        var fields = AuthHttp.fields(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("peanut-pest-active-learning.zip").build().toString())
                .body(output -> dataset.write(output, fields, includeSimulated));
    }

    @GetMapping("/catalog")
    ApiResult<?> catalog() {
        return ApiResult.ok(scans.catalog());
    }

    @PostMapping(value = "/detect/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResult<?> upload(HttpServletRequest request, @RequestParam long fieldId, @RequestParam MultipartFile file,
            @RequestParam(required = false) Double lat, @RequestParam(required = false) Double lng,
            @RequestParam(required = false) Instant capturedAt,
            @RequestParam(defaultValue = "auto") String slicingMode) throws IOException {
        checkField(request, fieldId);
        return saved(request, scans.upload(fieldId, file, lat, lng, capturedAt, null, slicingMode));
    }

    @PostMapping(value = "/detect/video", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResult<?> video(HttpServletRequest request, @RequestParam long fieldId, @RequestParam MultipartFile file,
            @RequestParam(required = false) Double lat, @RequestParam(required = false) Double lng,
            @RequestParam(required = false) Instant capturedAt) throws IOException {
        checkField(request, fieldId);
        return saved(request, scans.video(fieldId, file, lat, lng, capturedAt));
    }

    @PostMapping(value = "/detect/trap", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResult<?> trap(HttpServletRequest request, @RequestParam long fieldId, @RequestParam long deviceId,
            @RequestParam MultipartFile file, @RequestParam(required = false) Instant capturedAt) throws IOException {
        checkField(request, fieldId);
        return saved(request, scans.upload(fieldId, file, null, null, capturedAt, deviceId));
    }

    @PostMapping("/detect/iot-snapshot")
    ApiResult<?> snapshot(HttpServletRequest request, @RequestBody Snapshot options) throws IOException {
        checkField(request, options.fieldId());
        return saved(request, scans.snapshotDevice(options.fieldId(), options.deviceId(), options.demoSample()));
    }

    @GetMapping("/review-queue")
    ApiResult<?> queue(HttpServletRequest request, @RequestParam(required = false) Long fieldId,
            @RequestParam(defaultValue = "false") boolean includeSimulated, @RequestParam(defaultValue = "20") int limit) {
        return ApiResult.ok(priorities.queue(request, fieldId, includeSimulated, limit));
    }

    @GetMapping("/detections/stress-zones")
    ApiResult<?> stressZones(HttpServletRequest request, @RequestParam(required=false) Long fieldId) {
        return ApiResult.ok(workbench.stressZones(request, fieldId));
    }

    @GetMapping("/detections/spread-risk")
    ApiResult<?> spread(HttpServletRequest request, @RequestParam(required = false) Long fieldId,
            @RequestParam(defaultValue = "14") int days) {
        return ApiResult.ok(workbench.spread(request, fieldId, days));
    }

    @GetMapping(value="/detections/{id}/heatmap", produces=MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> heatmap(HttpServletRequest request, @PathVariable long id) throws IOException {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options","nosniff").body(workbench.heatmap(request, id));
    }

    @PostMapping("/detect/demo")
    ApiResult<?> demo(HttpServletRequest request, @RequestBody Demo options) throws IOException {
        checkField(request, options.fieldId());
        return saved(request, scans.demo(options.fieldId(), options.demoSample(), options.placeOnField()));
    }

    @PostMapping("/detect/flight/{flightId}")
    ApiResult<?> flight(HttpServletRequest request, @PathVariable long flightId) throws IOException {
        return saved(request, scans.scanFlight(request, flightId));
    }

    @GetMapping("/images/{fileName}")
    ResponseEntity<PathResource> image(HttpServletRequest request, @PathVariable String fileName) throws IOException {
        var scope = PestWorkbench.scope(AuthHttp.fields(request));
        boolean allowed = jdbc.sql("SELECT EXISTS(SELECT 1 FROM pest_detection" + scope.where() + " AND image_url=:image)")
                .params(scope.params()).param("image", PestScanService.IMAGE_URL + fileName).query(Boolean.class).single();
        if (!allowed) throw PestScanService.missing("图片不存在");
        var path = scans.image(fileName);
        MediaType media = fileName.endsWith(".jpg") ? MediaType.IMAGE_JPEG
                : fileName.endsWith(".webp") ? MediaType.parseMediaType("image/webp") : MediaType.IMAGE_PNG;
        return ResponseEntity.ok().contentType(media).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(new PathResource(path));
    }

    @GetMapping("/overview")
    ApiResult<?> overview(HttpServletRequest request, @RequestParam(required = false) Long fieldId) {
        return ApiResult.ok(workbench.overview(request, fieldId));
    }

    @GetMapping("/detections")
    ApiResult<?> detections(HttpServletRequest request, @ModelAttribute PestWorkbench.Filter filter) {
        return ApiResult.ok(workbench.list(request, filter));
    }

    @GetMapping("/detections/map")
    ApiResult<?> map(HttpServletRequest request, @RequestParam(required = false) Long fieldId,
            @RequestParam(defaultValue = "14") int days) {
        return ApiResult.ok(workbench.map(request, fieldId, days));
    }

    @GetMapping("/detections/{id}")
    ApiResult<?> detail(HttpServletRequest request, @PathVariable long id) {
        return ApiResult.ok(workbench.detail(request, id));
    }

    @PostMapping("/detections/{id}/expert")
    ApiResult<?> review(HttpServletRequest request, @PathVariable long id, @RequestBody PestWorkbench.Review review) {
        return ApiResult.ok(workbench.review(request, id, review));
    }

    @PostMapping("/detections/{id}/treat")
    ApiResult<?> treat(HttpServletRequest request, @PathVariable long id, @Valid @RequestBody PestWorkbench.Treatment treatment) {
        return ApiResult.ok(workbench.treat(request, id, treatment));
    }

    @DeleteMapping("/detections/{id}")
    ApiResult<?> delete(HttpServletRequest request, @PathVariable long id) {
        requireAdmin(request);
        removeImage(workbench.delete(request, id));
        removeHeatmap(id);
        return ApiResult.ok(null);
    }

    @DeleteMapping("/detections/simulated")
    ApiResult<?> deleteSimulated(HttpServletRequest request, @RequestParam(required = false) Long fieldId) {
        requireAdmin(request);
        var deleted = workbench.deleteSimulated(request, fieldId);
        deleted.forEach(item -> {
            removeImage(item.imageUrl());
            removeHeatmap(item.id());
        });
        return ApiResult.ok(java.util.Map.of("deleted", deleted.size()));
    }

    private ApiResult<?> saved(HttpServletRequest request, long id) {
        return ApiResult.ok(workbench.get(request, id, false, false));
    }

    private void checkField(HttpServletRequest request, long field) {
        AuthHttp.requireField(request, field, true);
        if (jdbc.sql("SELECT id FROM field WHERE id=:id").param("id", field).query(Long.class).optional().isEmpty()) {
            throw PestScanService.missing("地块不存在");
        }
    }

    private static void requireAdmin(HttpServletRequest request) {
        var user = AuthHttp.user(request);
        if (user != null && user.scoped()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可删除识别记录");
    }

    private void removeHeatmap(long id) {
        try {
            scans.deleteHeatmap(id);
        } catch (IOException failure) {
            LOG.warn("Could not remove pest heatmap {}", id, failure);
        }
    }

    private void removeImage(String url) {
        if (!url.startsWith(PestScanService.IMAGE_URL)) return;
        if (jdbc.sql("SELECT EXISTS(SELECT 1 FROM pest_detection WHERE image_url=:image)")
                .param("image", url).query(Boolean.class).single()) return;
        try {
            Files.deleteIfExists(scans.image(url.substring(PestScanService.IMAGE_URL.length())));
        } catch (IOException | ResponseStatusException failure) {
            LOG.warn("Could not remove pest image {}: {}", url, failure.toString());
        }
    }
}
