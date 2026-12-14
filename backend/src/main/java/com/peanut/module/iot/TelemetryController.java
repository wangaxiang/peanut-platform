package com.peanut.module.iot;

import com.peanut.common.ApiResult;
import com.peanut.module.patrol.PatrolDevice;
import com.peanut.module.patrol.PatrolDeviceService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.StringWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/iot")
class TelemetryController {
    private static final Map<String,Long> INTERVALS=Map.of("1m",60L,"5m",300L,"15m",900L,"1h",3600L,"6h",21600L,"1d",86400L);
    private final IotAccess access;
    private final PatrolDeviceService devices;
    private final IotCatalog catalog;
    private final IotInflux influx;

    record Query(List<Long> deviceIds, Long fieldId, List<String> metrics, Instant start, Instant end,
                 String interval, String source) {}
    record Latest(long id,String deviceName,String deviceSn,Long fieldId,String fieldName,String source,boolean online,
                  Instant lastSeenAt,Instant lastTelemetryAt, Integer sampleIntervalSeconds,
                  com.fasterxml.jackson.databind.JsonNode metrics, com.fasterxml.jackson.databind.JsonNode metricCodes) {
        static Latest of(PatrolDevice d) {
            return new Latest(d.id(),d.deviceName(),d.deviceSn(),d.fieldId(),d.fieldName(),d.accessMode(),d.online(),
                    d.lastSeenAt(),d.lastTelemetryAt(),d.sampleIntervalSeconds(),d.latestMetrics(),d.metricCodes());
        }
    }
    record Dataset(List<IotCatalog.Metric> metrics,List<IotInflux.Row> rows) {}
    record Table(List<IotCatalog.Metric> metrics,List<IotInflux.Row> rows,int total) {}
    record Summary(String metric,String unit,long count,Double min,Double max,Double average) {}

    TelemetryController(IotAccess access,PatrolDeviceService devices,IotCatalog catalog,IotInflux influx) {
        this.access=access;
        this.devices=devices;
        this.catalog=catalog;
        this.influx=influx;
    }

    @GetMapping("/telemetry/latest")
    ApiResult<List<Latest>> latest(HttpServletRequest request,@RequestParam(required=false) Long deviceId,
            @RequestParam(required=false) Long fieldId,@RequestParam(required=false) String source,
            @RequestParam(required=false) String keyword) {
        var actor=access.actor(request);
        checkField(actor,fieldId);
        if (deviceId!=null) {
            var device=device(actor,deviceId);
            return ApiResult.ok(List.of(Latest.of(device)));
        }
        return ApiResult.ok(search(actor,fieldId,source,keyword).stream().map(Latest::of).toList());
    }

    @GetMapping("/telemetry/history")
    ApiResult<Dataset> history(HttpServletRequest request,@ModelAttribute Query query) {
        return ApiResult.ok(load(access.actor(request),query));
    }

    @GetMapping("/telemetry/compare")
    ApiResult<Dataset> compare(HttpServletRequest request,@ModelAttribute Query query,
            @RequestParam(required=false) List<Long> fieldIds,@RequestParam(required=false) String metric) {
        var actor=access.actor(request);
        var codes=metric==null?query.metrics():List.of(metric);
        var selection=new Query(query.deviceIds(),query.fieldId(),codes,query.start(),query.end(),query.interval(),query.source());
        if (fieldIds==null || fieldIds.isEmpty()) return ApiResult.ok(load(actor,selection));
        if (fieldIds.size()>5 || (query.deviceIds()!=null && !query.deviceIds().isEmpty())) throw IotCatalog.bad("最多对比五个地块或设备");
        if (fieldIds.stream().anyMatch(java.util.Objects::isNull)) throw IotCatalog.bad("地块 ID 不能为空");
        var definitions=validate(selection);
        var rows=new java.util.ArrayList<IotInflux.Row>();
        for (Long field:fieldIds.stream().distinct().toList()) {
            checkField(actor,field);
            rows.addAll(influx.fieldHistory(field,codes,query.source(),query.start(),query.end(),query.interval()));
        }
        return ApiResult.ok(new Dataset(definitions,rows));
    }

    @GetMapping("/telemetry/summary")
    ApiResult<Summary> summary(HttpServletRequest request,@RequestParam long deviceId,@RequestParam String metric,
            @RequestParam Instant start,@RequestParam Instant end) {
        var actor=access.actor(request);
        var device=device(actor,deviceId);
        var definition=validate(new Query(List.of(deviceId),null,List.of(metric),start,end,"1d",null)).getFirst();
        return ApiResult.ok(influx.summary(device.id(),actor.fields()==null?null:device.fieldId(),definition,start,end));
    }

    @GetMapping({"/telemetry/table","/devices/{id}/telemetry/table"})
    ApiResult<Table> table(HttpServletRequest request,@PathVariable(required=false) Long id,@ModelAttribute Query query,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="50") int size,
            @RequestParam(required=false) List<Long> fieldIds) {
        if (page<0 || page>10000 || size<1 || size>200) throw IotCatalog.bad("分页范围无效");
        Dataset data;
        if (id==null) data=compare(request,query,fieldIds,null).data();
        else {
            var actor=access.actor(request);
            device(actor,id);
            var metrics=query.metrics()==null?catalog.capabilities(id).stream().limit(8).map(IotCatalog.Metric::code).toList():query.metrics();
            Instant end=query.end()==null?Instant.now():query.end();
            Instant start=query.start()==null?end.minus(Duration.ofDays(1)):query.start();
            data=metrics.isEmpty()?new Dataset(List.of(),List.of()):load(actor,new Query(List.of(id),query.fieldId(),metrics,start,end,
                    query.interval()==null?"15m":query.interval(),query.source()));
        }
        int start=Math.min(page*size,data.rows().size());
        return ApiResult.ok(new Table(data.metrics(),data.rows().subList(start,Math.min(start+size,data.rows().size())),data.rows().size()));
    }

    @GetMapping("/telemetry/export")
    ResponseEntity<byte[]> export(HttpServletRequest request,@ModelAttribute Query query,
            @RequestParam(required=false) List<Long> fieldIds) throws IOException {
        var data=compare(request,query,fieldIds,null).data();
        var units=data.metrics().stream().collect(Collectors.toMap(IotCatalog.Metric::code,IotCatalog.Metric::canonicalUnit));
        var output=new StringWriter();
        output.write("\ufeff");
        try(var csv=new CSVPrinter(output,CSVFormat.DEFAULT)) {
            csv.printRecord("timestamp","device_id","field_id","source","metric","value","unit","quality");
            for(var row:data.rows()) csv.printRecord(row.time(),row.deviceId(),row.fieldId(),row.source(),row.metric(),
                    row.value(),csvText(units.get(row.metric())),row.quality());
        }
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=telemetry.csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(output.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private Dataset load(IotAccess.Actor actor,Query query) {
        checkField(actor,query.fieldId());
        var definitions=validate(query);
        var selection=query.deviceIds();
        if (selection==null || selection.isEmpty() || selection.size()>5) throw IotCatalog.bad("请选择一至五台设备");
        if (selection.stream().anyMatch(java.util.Objects::isNull)) throw IotCatalog.bad("设备 ID 不能为空");
        var matching=selection.stream().distinct().map(id -> device(actor,id)).filter(row ->
                (query.fieldId()==null || query.fieldId().equals(row.fieldId()))
                && (query.source()==null || query.source().equals(row.accessMode()))).toList();
        if (query.fieldId()!=null || actor.fields()==null) {
            return new Dataset(definitions,influx.history(matching.stream().map(PatrolDevice::id).toList(),query.fieldId(),
                    query.metrics(),query.source(),query.start(),query.end(),query.interval()));
        }
        var rows=new java.util.ArrayList<IotInflux.Row>();
        matching.stream().collect(Collectors.groupingBy(PatrolDevice::fieldId)).forEach((field,group)-> rows.addAll(
                influx.history(group.stream().map(PatrolDevice::id).toList(),field,query.metrics(),query.source(),
                        query.start(),query.end(),query.interval())));
        rows.sort(java.util.Comparator.comparing(IotInflux.Row::time).thenComparing(IotInflux.Row::deviceId).thenComparing(IotInflux.Row::metric));
        return new Dataset(definitions,rows);
    }

    private List<IotCatalog.Metric> validate(Query query) {
        Long interval=INTERVALS.get(query.interval()==null?"":query.interval());
        if (interval==null || query.start()==null || query.end()==null || !query.start().isBefore(query.end())
                || query.start().isBefore(Instant.now().minus(Duration.ofDays(366)))
                || query.end().isAfter(Instant.now().plus(Duration.ofMinutes(15)))) throw IotCatalog.bad("时间范围或聚合间隔无效");
        long span=Duration.between(query.start(),query.end()).toSeconds();
        if (span>Duration.ofDays(31).toSeconds() || span/interval>2000) throw IotCatalog.bad("最多查询 31 天、2000 个时间窗口，请增加聚合间隔");
        if (query.metrics()==null || query.metrics().isEmpty() || query.metrics().size()>8) throw IotCatalog.bad("请选择一至八项指标");
        validateSource(query.source());
        var selected=Set.copyOf(query.metrics());
        var definitions=catalog.metrics().stream().filter(row -> selected.contains(row.code())).toList();
        if (definitions.size()!=selected.size()) throw IotCatalog.bad("包含未知指标");
        return definitions;
    }

    private List<PatrolDevice> search(IotAccess.Actor actor,Long field,String source,String keyword) {
        validateSource(source);
        return devices.list(null,field,null,null,keyword,null,source,null,actor.fields(),
                PageRequest.of(0,200,org.springframework.data.domain.Sort.by("deviceName"))).getContent();
    }

    private static void validateSource(String source) {
        if (source!=null && !List.of("real","simulated").contains(source)) throw IotCatalog.bad("数据来源无效");
    }

    private PatrolDevice device(IotAccess.Actor actor,long id) {
        var device=devices.get(id);
        actor.checkField(device.fieldId());
        return device;
    }

    private static void checkField(IotAccess.Actor actor,Long field) {
        if (field!=null) actor.checkField(field);
    }

    private static String csvText(String value) {
        return value.matches("^[=+@\\-\\t\\r].*")?"'"+value:value;
    }
}
