package com.peanut.module.prescription;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.common.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/prescriptions")
public class PrescriptionApi {
    public record Create(@Positive long fieldId, Long flightId,
                  @NotNull @Pattern(regexp="fertilize|spray") String mapType,
                  @Size(max=160) String title, @Size(max=40) String growthStage,
                  @Pattern(regexp="ndvi_soil|pest_hotspot|template_manual") String sourceMode,
                  @Min(8) @Max(50) Integer gridSizeM,
                  @Pattern(regexp="drone|boom_sprayer|spreader|manual") String applicatorMode,
                  @Size(max=64) String targetPestCode, @Size(max=120) String chemicalName,
                  @DecimalMin("0.01") @Digits(integer=6,fraction=2) BigDecimal waterVolumeLPerMu,
                  @Min(200) @Max(600) Integer targetYieldKgMu, Boolean includeSimulatedHotspots) {}
    record DemoDevice(@Positive long fieldId,@NotNull @Pattern(regexp="fertilize|spray") String mapType) {}
    record Edit(@NotNull JsonNode zones, @Size(max=160) String title, @Size(max=120) String chemicalName,
                @Pattern(regexp="drone|boom_sprayer|spreader|manual") String applicatorMode,
                @DecimalMin("0.01") @Digits(integer=6,fraction=2) BigDecimal waterVolumeLPerMu) {}
    record Confirm(@NotNull @Pattern(regexp="mqtt_device|offline_export|manual_record") String executionMode,
                   @Positive Long deviceId, boolean acknowledgeWarnings, @Size(max=2000) String overrideBlockReason) {}
    record Complete(@DecimalMin("0") @Digits(integer=8,fraction=2) BigDecimal actualAmount,
                    @Size(max=50) String operator, @Size(max=4000) String remark, Boolean writeFarmEvent) {}

    private final PrescriptionService service;
    private final PrescriptionStore store;
    private final PrescriptionContext context;
    private final PrescriptionEngine engine;
    private final PrescriptionLedger ledger;
    private final PrescriptionAccess access;

    PrescriptionApi(PrescriptionService service, PrescriptionStore store, PrescriptionContext context,
                    PrescriptionEngine engine, PrescriptionLedger ledger, PrescriptionAccess access) {
        this.service=service;
        this.store=store;
        this.context=context;
        this.engine=engine;
        this.ledger=ledger;
        this.access=access;
    }

    @PostMapping("/demo-device")
    ApiResult<?> demoDevice(HttpServletRequest req,@Valid @RequestBody DemoDevice body) {
        access.check(req,body.fieldId(),true);
        return ApiResult.ok(service.demoDevice(body.fieldId(),body.mapType()));
    }

    @GetMapping("/context")
    ApiResult<?> context(HttpServletRequest req, @RequestParam long fieldId) {
        access.check(req,fieldId,false);
        return ApiResult.ok(context.load(fieldId).response());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ApiResult<?> create(HttpServletRequest req,@Valid @RequestBody Create data) {
        return ApiResult.ok(service.create(req,data));
    }

    @GetMapping
    ApiResult<?> list(HttpServletRequest req,@RequestParam(required=false) Long fieldId,
                      @RequestParam(required=false) String mapType,@RequestParam(required=false) String status,
                      @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) {
        if (page<0 || size<1 || size>100) throw PrescriptionAccess.bad("分页范围无效");
        return ApiResult.ok(store.list(access.scope(req,fieldId),mapType,status,page,size));
    }

    @GetMapping("/latest-by-field")
    ApiResult<?> latest(HttpServletRequest req,@RequestParam long fieldId) {
        access.check(req,fieldId,false);
        return ApiResult.ok(store.latest(fieldId));
    }

    @GetMapping("/ledger")
    ApiResult<?> ledger(HttpServletRequest req,@RequestParam(required=false) Long fieldId,
                        @RequestParam(required=false) String mapType,@RequestParam(defaultValue="90") int days) {
        if (days<1 || days>3650) throw PrescriptionAccess.bad("days 必须介于 1 和 3650");
        return ApiResult.ok(ledger.read(access.scope(req,fieldId),mapType,days));
    }

    @GetMapping("/{id}")
    ApiResult<?> detail(HttpServletRequest req,@PathVariable long id) {
        var row=store.require(id,false);
        access.check(req,row.path("field_id").asLong(),false);
        return ApiResult.ok(store.detail(row));
    }

    @PutMapping("/{id}/zones")
    ApiResult<?> edit(HttpServletRequest req,@PathVariable long id,@Valid @RequestBody Edit data) {
        return ApiResult.ok(service.edit(req,id,data));
    }

    @PostMapping("/{id}/reset-zones")
    ApiResult<?> reset(HttpServletRequest req,@PathVariable long id) {
        return ApiResult.ok(service.edit(req,id,null));
    }

    @PostMapping("/{id}/duplicate")
    @ResponseStatus(HttpStatus.CREATED)
    ApiResult<?> duplicate(HttpServletRequest req,@PathVariable long id) {
        return ApiResult.ok(service.duplicate(req,id));
    }

    @DeleteMapping("/{id}")
    ApiResult<?> delete(HttpServletRequest req,@PathVariable long id) {
        service.delete(req,id);
        return ApiResult.ok(null);
    }

    @PostMapping("/{id}/confirm")
    ApiResult<?> confirm(HttpServletRequest req,@PathVariable long id,@Valid @RequestBody Confirm data) {
        return ApiResult.ok(service.confirm(req,id,data));
    }

    @PostMapping("/{id}/complete")
    ApiResult<?> complete(HttpServletRequest req,@PathVariable long id,@Valid @RequestBody Complete data) {
        return ApiResult.ok(service.complete(req,id,data));
    }

    @PostMapping("/{id}/cancel")
    ApiResult<?> cancel(HttpServletRequest req,@PathVariable long id) {
        return ApiResult.ok(service.cancel(req,id));
    }

    @GetMapping("/{id}/export")
    ResponseEntity<byte[]> export(HttpServletRequest req,@PathVariable long id,
                                  @RequestParam(defaultValue="geojson") String format) {
        var row=store.require(id,false);
        access.check(req,row.path("field_id").asLong(),false);
        boolean shapefile=switch (format) {
            case "shapefile" -> true;
            case "geojson" -> false;
            default -> throw PrescriptionAccess.bad("仅支持 geojson 和 shapefile");
        };
        var bytes=shapefile ? engine.export(row) : row.path("zones").toString()
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(shapefile ? "application/zip" : "application/geo+json"))
                .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\"prescription-"+id+(shapefile?".zip":".geojson")+"\"")
                .body(bytes);
    }
}
