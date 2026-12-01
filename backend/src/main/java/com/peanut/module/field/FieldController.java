package com.peanut.module.field;

import com.peanut.common.ApiResult;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;
import com.peanut.module.auth.AuthHttp;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/fields")
public class FieldController {
    private final FieldService fields;
    private final com.peanut.module.iot.AgronomyTelemetry telemetry;
    private final java.time.Clock clock;

    public FieldController(FieldService fields, com.peanut.module.iot.AgronomyTelemetry telemetry, java.time.Clock clock) {
        this.fields = fields;
        this.telemetry = telemetry;
        this.clock = clock;
    }

    @GetMapping("/{id}/weather")
    public ApiResult<com.peanut.module.iot.AgronomyTelemetry.Reading> weather(@PathVariable long id, HttpServletRequest request) {
        AuthHttp.requireField(request, id, false);
        if (!fields.exists(id)) throw FieldService.fieldNotFound(id);
        return ApiResult.ok(telemetry.latestWeather(id, clock.instant()));
    }

    @PostMapping
    public ApiResult<FieldVO> create(@Valid @RequestBody FieldCreateRequest request) {
        return ApiResult.ok(fields.create(request));
    }

    @GetMapping
    public ApiResult<Page<FieldVO>> list(@RequestParam(defaultValue = "") String keyword,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable, HttpServletRequest request) {
        return ApiResult.ok(fields.list(keyword, pageable, AuthHttp.fields(request)));
    }

    @GetMapping("/{id}")
    public ApiResult<FieldVO> get(@PathVariable long id, HttpServletRequest request) {
        AuthHttp.requireField(request, id, false);
        return ApiResult.ok(fields.get(id));
    }

    @PutMapping("/{id}")
    public ApiResult<FieldVO> update(@PathVariable long id, @Valid @RequestBody FieldCreateRequest request, HttpServletRequest http) {
        AuthHttp.requireField(http, id, true);
        return ApiResult.ok(fields.update(id, request));
    }

    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(@PathVariable long id, HttpServletRequest request) {
        AuthHttp.requireField(request, id, true);
        fields.delete(id);
        return ApiResult.ok(null);
    }

    @GetMapping("/stats")
    public ApiResult<FieldStats> stats(HttpServletRequest request) {
        return ApiResult.ok(fields.stats(AuthHttp.fields(request)));
    }
}
