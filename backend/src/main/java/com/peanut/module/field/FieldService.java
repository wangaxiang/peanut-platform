package com.peanut.module.field;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.io.ParseException;
import com.peanut.module.iot.AgronomyTelemetry;
import org.springframework.beans.factory.annotation.Autowired;
import org.locationtech.jts.io.geojson.GeoJsonReader;
import org.locationtech.jts.io.geojson.GeoJsonWriter;
import org.locationtech.jts.operation.valid.IsValidOp;
import org.locationtech.jts.operation.valid.TopologyValidationError;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true)
public class FieldService {
    private static final Set<String> SORT_PROPERTIES = Set.of("id", "name", "areaMu", "soilType",
            "variety", "sowDate", "ownerName", "createdAt", "updatedAt");

    private final FieldRepository fields;
    private final Clock clock;
    private final ObjectMapper json;

    private final AgronomyTelemetry telemetry;
    private final DemoScenarioService scenarios;

    FieldService(FieldRepository fields, Clock clock, ObjectMapper json) {
        this(fields, clock, json, null,new DemoScenarioService(clock));
    }

    @Autowired
    public FieldService(FieldRepository fields, Clock clock, ObjectMapper json, AgronomyTelemetry telemetry, DemoScenarioService scenarios) {
        this.scenarios=scenarios;
        this.fields = fields;
        this.clock = clock.withZone(Agronomy.ZONE);
        this.json = json;
        this.telemetry = telemetry;
    }

    @Transactional
    public FieldVO create(FieldCreateRequest request) {
        Field field = new Field();
        apply(field, request);
        return response(fields.save(field), LocalDate.now(clock));
    }

    @Transactional
    public FieldVO update(long id, FieldCreateRequest request) {
        if (fields.lockForWrite(id).isEmpty()) throw fieldNotFound(id);
        Field field = requireField(id);
        apply(field, request);
        return response(field, LocalDate.now(clock));
    }

    public boolean exists(long id) { return fields.existsById(id); }

    public FieldVO get(long id) {
        return response(requireField(id), LocalDate.now(clock));
    }

    public Page<FieldVO> list(String keyword, Pageable pageable) { return list(keyword, pageable, null); }

    public Page<FieldVO> list(String keyword, Pageable pageable, List<Long> ids) {
        for (Sort.Order order : pageable.getSort()) {
            if (!SORT_PROPERTIES.contains(order.getProperty())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported sort field: " + order.getProperty());
            }
        }
        String escaped = keyword.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_");
        Sort sort = pageable.getSort();
        if (sort.getOrderFor("id") == null) {
            sort = sort.and(Sort.by(Sort.Direction.DESC, "id"));
        }
        Pageable sorted = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort);
        LocalDate today = LocalDate.now(clock);
        String pattern = "%" + escaped + "%";
        if (ids != null && ids.isEmpty()) return Page.empty(sorted);
        var page = ids == null ? fields.search(pattern, sorted) : fields.searchScoped(pattern, ids, sorted);
        var harvests = harvestDates(page.stream().map(field -> field.id).toList(),today);
        var sowDates = new java.util.HashMap<Long, LocalDate>();
        for (Field field : page) {
            if (needsGdd(field,today,harvests.get(field.id))) sowDates.put(field.id, field.sowDate);
        }
        var gdd = telemetry == null ? java.util.Map.<Long, Double>of()
                : telemetry.gddBatch(sowDates, today, clock.getZone());
        return page.map(field -> response(field, today, gdd.get(field.id), harvests.get(field.id)));
    }

    @Transactional
    public void delete(long id) {
        if (fields.lockForWrite(id).isEmpty()) throw fieldNotFound(id);
        long devices = fields.countBoundDevices(id);
        if (devices > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "该地块已绑定 " + devices + " 台设备，请先解绑或迁移后再删除");
        }
        fields.delete(requireField(id));
        fields.flush();
    }

    public FieldStats stats() {
        return stats(null);
    }

    public FieldStats stats(List<Long> ids) {
        if (ids != null && ids.isEmpty()) return new FieldStats(0, BigDecimal.ZERO, List.of());
        var totals = ids == null ? fields.summarizeByVariety() : fields.summarizeScoped(ids);
        List<FieldStats.VarietyStats> varieties = totals.stream()
                .map(row -> new FieldStats.VarietyStats(row.getVariety(), row.getCount(), row.getAreaMu()))
                .toList();
        long count = varieties.stream().mapToLong(FieldStats.VarietyStats::count).sum();
        BigDecimal area = varieties.stream().map(FieldStats.VarietyStats::areaMu)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new FieldStats(count, area, varieties);
    }

    public String growthStageAt(long fieldId, java.time.Instant capturedAt) {
        Field field = requireField(fieldId);
        LocalDate date = LocalDate.ofInstant(capturedAt, clock.getZone());
        LocalDate harvest=harvestDates(List.of(fieldId),date).get(fieldId);
        return growth(field,date,accumulation(field,date,harvest),harvest).stage();
    }

    public String calcGrowthStage(LocalDate sowDate) {
        return Agronomy.stage(sowDate, LocalDate.now(clock), 125, null, null, null);
    }

    public Long calcDaysAfterSow(LocalDate sowDate) {
        return daysAfterSow(sowDate, LocalDate.now(clock));
    }

    static ResponseStatusException fieldNotFound(long id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Field " + id + " was not found");
    }

    private Field requireField(long id) {
        return fields.findById(id).orElseThrow(() -> fieldNotFound(id));
    }

    private void apply(Field field, FieldCreateRequest request) {
        Polygon polygon = parsePolygon(request.geometry());
        boolean calibrated = request.calibratedGrowthStage() != null && !request.calibratedGrowthStage().isBlank();
        if (calibrated != (request.calibratedStageAt() != null)
                || (calibrated && request.calibratedStageAt().isAfter(LocalDate.now(clock)))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供有效的生育期和校正日期");
        }
        BigDecimal rawArea = fields.calculateAreaMu(request.geometry());
        if (rawArea.compareTo(new BigDecimal("0.01")) < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "地块面积至少为 0.01 亩");
        }
        BigDecimal area = rawArea.setScale(2, RoundingMode.HALF_UP);
        if (area.precision() > 10) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Field area exceeds the supported range");
        }
        field.update(request, polygon, area, OffsetDateTime.now(clock));
    }

    private FieldVO response(Field field, LocalDate today) {
        LocalDate harvest=field.id == null ? null : harvestDates(List.of(field.id),today).get(field.id);
        return response(field,today,accumulation(field,today,harvest),harvest);
    }

    private Map<Long, LocalDate> harvestDates(List<Long> ids, LocalDate through) {
        if (ids.isEmpty()) return Map.of();
        return fields.harvestDates(ids,through).stream()
                .collect(Collectors.toMap(FieldRepository.HarvestDate::getFieldId,FieldRepository.HarvestDate::getHarvestDate));
    }

    private Double accumulation(Field field, LocalDate date, LocalDate harvest) {
        return telemetry != null && needsGdd(field,date,harvest)
                ? telemetry.gdd(field.id,field.sowDate,date,clock.getZone()) : null;
    }

    private Agronomy.Growth growth(Field field, LocalDate today, Double gdd, LocalDate harvest) {
        return Agronomy.growth(field.sowDate,today,field.varietyCycleDays,gdd,
                field.calibratedGrowthStage,field.calibratedStageAt,harvest);
    }

    private FieldVO response(Field field, LocalDate today, Double gdd, LocalDate harvest) {
        GeoJsonWriter writer = new GeoJsonWriter(15);
        writer.setEncodeCRS(false);
        JsonNode geometry;
        try {
            geometry = json.readTree(writer.write(field.geometry));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize field geometry", exception);
        }
        var growth = scenarios.growth(scenarios.snapshot(),growth(field,today,gdd,harvest));
        return new FieldVO(field.id, field.name, geometry, field.areaMu, field.soilType,
                field.variety, field.sowDate, field.ownerName, field.remark, field.createdAt,
                field.updatedAt, growth.stage(), growth.daysAfterSow(),
                field.fieldCapacityVwc, field.varietyCycleDays, field.calibratedGrowthStage, field.calibratedStageAt,
                growth.source(), growth.calibrationDaysRemaining());
    }

    private Long daysAfterSow(LocalDate sowDate, LocalDate today) {
        return sowDate == null ? null : ChronoUnit.DAYS.between(sowDate, today);
    }

    private boolean needsGdd(Field field, LocalDate today, LocalDate harvest) {
        return harvest == null && field.id != null && field.sowDate != null && !field.sowDate.plusDays(14).isAfter(today)
                && (field.calibratedStageAt == null || field.calibratedStageAt.isBefore(field.sowDate)
                    || !Agronomy.recent(field.calibratedStageAt, today));
    }

    private Polygon parsePolygon(String input) {
        try {
            JsonNode geometry = json.readTree(input);
            validateCoordinates(geometry);
            Geometry parsed = new GeoJsonReader().read(geometry.toString());
            if (!(parsed instanceof Polygon polygon) || polygon.isEmpty()) {
                throw invalidPolygon("地块边界至少需要三个不同的拐点。");
            }
            TopologyValidationError error = new IsValidOp(polygon).getValidationError();
            if (error != null) {
                String message = switch (error.getErrorType()) {
                    case TopologyValidationError.SELF_INTERSECTION, TopologyValidationError.RING_SELF_INTERSECTION
                            -> "地块边界线有交叉。请沿边缘依次点击拐点，再完成绘制。";
                    case TopologyValidationError.TOO_FEW_POINTS -> "地块边界至少需要三个不同的拐点。";
                    case TopologyValidationError.RING_NOT_CLOSED -> "地块边界没有闭合，请重画后点击「完成绘制」。";
                    default -> "地块边界形状无效，请沿地块边缘重新绘制。";
                };
                throw invalidPolygon(message);
            }
            polygon.setSRID(4326);
            return polygon;
        } catch (JsonProcessingException | ParseException | IllegalArgumentException exception) {
            throw invalidPolygon("地块边界的数据格式无效，请返回地图重新绘制。");
        }
    }

    private void validateCoordinates(JsonNode geometry) {
        if (geometry == null || geometry.has("crs") || !"Polygon".equals(geometry.path("type").asText())) {
            throw invalidPolygon("地块边界必须是 WGS84 多边形，请重新绘制。");
        }
        JsonNode coordinates = geometry.path("coordinates");
        if (!coordinates.isArray() || coordinates.isEmpty()) {
            throw invalidPolygon("地块边界至少需要三个不同的拐点。");
        }
        for (JsonNode ring : coordinates) {
            if (!ring.isArray() || ring.size() < 4) {
                throw invalidPolygon("地块边界至少需要三个不同的拐点。");
            }
            for (JsonNode point : ring) {
                if (!point.isArray() || point.size() != 2
                        || !withinBounds(point.get(0), 180) || !withinBounds(point.get(1), 90)) {
                    throw invalidPolygon("地块边界的经纬度无效，请在地图上重新绘制。");
                }
            }
            JsonNode first = ring.get(0);
            JsonNode last = ring.get(ring.size() - 1);
            if (first.get(0).doubleValue() != last.get(0).doubleValue()
                    || first.get(1).doubleValue() != last.get(1).doubleValue()) {
                throw invalidPolygon("地块边界没有闭合，请重画后点击「完成绘制」。");
            }
        }
    }

    private boolean withinBounds(JsonNode coordinate, int limit) {
        return coordinate.isNumber() && Math.abs(coordinate.doubleValue()) <= limit;
    }

    private static ResponseStatusException invalidPolygon(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
