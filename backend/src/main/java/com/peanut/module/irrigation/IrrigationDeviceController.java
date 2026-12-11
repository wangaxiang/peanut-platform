package com.peanut.module.irrigation;

import com.peanut.common.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/irrigation/devices")
class IrrigationDeviceController {
    public record Create(@Positive long fieldId, @NotBlank @Pattern(regexp=IrrigationProtocol.SERIAL) String deviceSn,
                         @NotBlank @Size(max=100) String deviceName, @Pattern(regexp="real|simulated") String accessMode,
                         @Min(1) @Max(16) Integer zoneCount, @Size(max=16) List<String> zoneNames,
                         @DecimalMin("0.01") @Digits(integer=6,fraction=2) BigDecimal maxFlowLmin,
                         @Size(max=4000) String remark) {}
    public record Edit(@Positive Long fieldId, @Size(min=1,max=100) @Pattern(regexp="(?s).*\\S.*") String deviceName,
                       @Min(1) @Max(16) Integer zoneCount, @Size(max=16) List<String> zoneNames,
                       @Pattern(regexp="active|inactive|maintenance") String status,
                       @DecimalMin("0.01") @Digits(integer=6,fraction=2) BigDecimal maxFlowLmin,
                       @Size(max=4000) String remark) {}
    record Demo(@Positive long fieldId) {}

    private final IrrigationDeviceService devices;
    IrrigationDeviceController(IrrigationDeviceService devices) { this.devices = devices; }

    @PostMapping
    ResponseEntity<ApiResult<IrrigationDeviceService.Registration>> register(HttpServletRequest request,
                                                                            @Valid @RequestBody Create body) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(ApiResult.ok(devices.register(request, body)));
    }

    @PostMapping("/demo")
    ApiResult<?> demo(HttpServletRequest request, @Valid @RequestBody Demo body) {
        return ApiResult.ok(devices.demo(request, body.fieldId()));
    }

    @GetMapping
    ApiResult<?> list(HttpServletRequest request, @RequestParam(required=false) Long fieldId) {
        return ApiResult.ok(devices.list(request, fieldId));
    }

    @GetMapping({"/{id}", "/{id}/status"})
    ApiResult<?> detail(HttpServletRequest request, @PathVariable long id) {
        return ApiResult.ok(devices.detail(request, id));
    }

    @PutMapping("/{id}")
    ApiResult<?> update(HttpServletRequest request, @PathVariable long id, @Valid @RequestBody Edit body) {
        return ApiResult.ok(devices.update(request, id, body));
    }

    @DeleteMapping("/{id}")
    ApiResult<?> retire(HttpServletRequest request, @PathVariable long id) {
        devices.retire(request, id);
        return ApiResult.ok(null);
    }
}
