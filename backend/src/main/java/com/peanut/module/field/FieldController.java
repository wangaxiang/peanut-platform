package com.peanut.module.field;

import com.peanut.common.ApiResult;
import jakarta.validation.Valid;
import java.util.List;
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
    private final FieldWeather weather;
    private final FieldOverview overview;
    private final PeanutAgronomyRadar radar;
    private final SeasonStoryboardService storyboard;
    private final FieldEconomicsService economics;
    private final PeanutYieldService yieldService;

    public FieldController(FieldService fields, FieldWeather weather, FieldOverview overview,PeanutAgronomyRadar radar,
                           SeasonStoryboardService storyboard, FieldEconomicsService economics, PeanutYieldService yieldService) {
        this.storyboard = storyboard;
        this.economics = economics;
        this.yieldService = yieldService;
        this.radar=radar;
        this.fields = fields;
        this.weather = weather;
        this.overview = overview;
    }

    @GetMapping("/{id}/weather")
    public ApiResult<FieldWeather.Observation> weather(@PathVariable long id, HttpServletRequest request) {
        AuthHttp.requireField(request, id, false);
        if (!fields.exists(id)) throw FieldService.fieldNotFound(id);
        return ApiResult.ok(weather.current(id));
    }

    @GetMapping("/map-metrics")
    public ApiResult<List<FieldOverview.Metrics>> mapMetrics(HttpServletRequest request) {
        return ApiResult.ok(overview.metrics(AuthHttp.fields(request)));
    }

    @GetMapping("/agronomy")
    public ApiResult<java.util.Map<String, Object>> agronomy() {
        return ApiResult.ok(java.util.Map.of("moisture",Agronomy.moistureRanges(),
                "varietyCycles",Field.VARIETY_CYCLES,"soilCapacity",Field.SOIL_CAPACITY));
    }

    @GetMapping("/{id}/agronomy-radar")
    public ApiResult<PeanutAgronomyRadar.RadarReport> radar(@PathVariable long id,HttpServletRequest request) {
        AuthHttp.requireField(request,id,false);
        return ApiResult.ok(radar.read(id));
    }

    @GetMapping("/{id}/storyboard")
    public ApiResult<SeasonStoryboardService.Storyboard> storyboard(@PathVariable long id, HttpServletRequest request) {
        AuthHttp.requireField(request,id,false);
        return ApiResult.ok(storyboard.read(id));
    }

    @GetMapping("/economics")
    public ApiResult<FieldEconomicsService.Report> economics(@RequestParam(required=false) Long fieldId,
            @RequestParam(defaultValue="180") int days, HttpServletRequest request) {
        if (fieldId!=null) AuthHttp.requireField(request,fieldId,false);
        return ApiResult.ok(economics.read(fieldId,AuthHttp.fields(request),days));
    }

    @PutMapping("/{id}/economics-profile")
    public ApiResult<FieldEconomicsService.Profile> economicsProfile(@PathVariable long id,
            @RequestBody FieldEconomicsService.Profile profile, HttpServletRequest request) {
        AuthHttp.requireField(request,id,true);
        return ApiResult.ok(economics.save(id,profile));
    }

    @GetMapping("/{id}/yield-evaluation")
    public ApiResult<PeanutYieldEngine.Evaluation> yieldEvaluation(@PathVariable long id, HttpServletRequest request) {
        AuthHttp.requireField(request, id, false);
        return ApiResult.ok(yieldService.evaluate(id));
    }

    @PostMapping("/{id}/yield-calibration")
    public ApiResult<PeanutYieldEngine.Evaluation> yieldCalibration(@PathVariable long id,
            @RequestBody PeanutYieldService.CalibrationRequest body, HttpServletRequest request) {
        AuthHttp.requireField(request, id, true);
        return ApiResult.ok(yieldService.calibrate(id, body));
    }

    @GetMapping("/{id}/summary")
    public ApiResult<FieldOverview.Summary> summary(@PathVariable long id, HttpServletRequest request) {
        AuthHttp.requireField(request, id, false);
        var metrics = overview.metrics(List.of(id)).stream().findFirst()
                .orElseThrow(() -> FieldService.fieldNotFound(id));
        return ApiResult.ok(new FieldOverview.Summary(metrics,
                weather.daily(id, fields.get(id).currentGrowthStage(), metrics.currentMoisture())));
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
