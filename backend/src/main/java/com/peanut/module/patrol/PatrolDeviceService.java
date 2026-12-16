package com.peanut.module.patrol;

import static com.peanut.module.patrol.PatrolDeviceRequests.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.iot.IotCatalog;
import com.peanut.module.iot.IotAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PatrolDeviceService {
    public record StatusChanged(long id) {}
    private static final List<String> STATUSES = List.of("active", "inactive", "maintenance", "retired");
    static final List<String> METRICS = List.of("soil_temp", "soil_moisture", "soil_n", "soil_p", "soil_k");
    static final String SERIAL = "[A-Za-z0-9_-]{1,64}";
    private final PatrolDeviceRepository devices;
    private final PatrolRepository patrol;
    private final IotCatalog catalog;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final Map<String, Long> timeoutSeconds;

    PatrolDeviceService(PatrolDeviceRepository devices, PatrolRepository patrol, IotCatalog catalog, ObjectMapper json,
            ApplicationEventPublisher events,
            @Value("${patrol.offline.drone-seconds:90}") long drone,
            @Value("${patrol.offline.dock-seconds:180}") long dock,
            @Value("${patrol.offline.sensor-seconds:180}") long sensor) {
        this.devices = devices;
        this.patrol = patrol;
        this.catalog = catalog;
        this.json = json;
        this.events = events;
        if (drone <= 0 || dock <= 0 || sensor <= 0) {
            throw new IllegalArgumentException("Patrol device offline thresholds must be positive");
        }
        timeoutSeconds = Map.of("drone", drone, "dock", dock, "sensor", sensor);
    }

    public Page<PatrolDevice> list(String type, Long fieldId, String status, Boolean online, String keyword,
            Long taskFieldId, String source, Long groupId, List<Long> allowedFields, Pageable page) {
        if ((status != null && !STATUSES.contains(status) && !"in_use".equals(status))
                || (source != null && !List.of("simulated","real").contains(source))) {
            throw bad("设备类型或业务状态无效");
        }
        if (type != null) catalog.type(type);
        return devices.list(type,fieldId,status,online,keyword,taskFieldId,source,groupId,allowedFields,page);
    }

    Map<String, Object> stats(List<Long> fields) {
        var types = devices.stats(fields);
        Totals total = types.values().stream().reduce(new Totals(0,0,0,0), Totals::plus);
        return Map.of("total",total.total(),"online",total.online(),"offline",total.offline(),
                "maintenance",total.maintenance(), "retired",devices.retiredCount(fields),"byType",types);
    }

    public PatrolDevice get(long id) {
        return devices.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "设备不存在"));
    }

    public List<PatrolDevice> getAll(List<Long> ids) {
        return devices.findAll(ids);
    }

    @Transactional
    public PatrolDevice create(DeviceInput input, String actor) {
        devices.lockRegistry();
        var type = validateMetadata(input,null);
        long id = devices.insert(input).orElseThrow(() -> bad("设备序列号已登记"));
        extend(id,input,type,null);
        catalog.event(id,input.fieldId(),"device_created","登记设备",actor,null);
        return get(id);
    }

    @Transactional
    public PatrolDevice update(long id, DeviceInput input, String actor) {
        devices.lockRegistry();
        PatrolDevice current = get(id);
        mutable(current);
        if (!current.deviceSn().equals(input.deviceSn()) || !current.deviceType().equals(input.deviceType())) {
            throw bad("设备类型和序列号在登记后固定");
        }
        var type = validateMetadata(input,id);
        devices.update(id, input);
        extend(id,input,type,current);
        catalog.event(id,input.fieldId(),"device_updated","编辑设备",actor,null);
        return get(id);
    }

    @Transactional
    public PatrolDevice setStatus(long id, String status, String actor) {
        devices.lockRegistry();
        PatrolDevice current = get(id);
        mutable(current);
        if ("active".equals(status) && !catalog.type(current.deviceType()).enabled()) throw bad("请先启用设备类型");
        devices.setStatus(id,status,null);
        events.publishEvent(new StatusChanged(id));
        catalog.event(id,current.fieldId(),"device_status","修改设备状态",actor,json.createObjectNode().put("status",status));
        return get(id);
    }

    @Transactional
    public PatrolDevice retire(long id, String reason, boolean unbindTasks, IotAccess.Actor actor) {
        devices.lockRegistry();
        devices.lockDevice(id);
        PatrolDevice device = get(id);
        actor.checkField(device.fieldId());
        if ("retired".equals(device.status())) {
            devices.disableCredentials(id);
            return device;
        }
        if (unbindTasks) {
            if (devices.hasRunningFlight(id) || devices.hasActiveChildren(id)) {
                throw conflict("设备仍关联未结束飞行或在用子设备，暂不能退役");
            }
            devices.taskFields(id).forEach(actor::checkField);
            devices.unbindTasks(id);
        } else if (devices.hasActiveReferences(id)) {
            throw conflict("设备仍关联启用任务、未结束飞行或在用子设备，可在无运行航班时选择暂停并解绑任务");
        }
        devices.setStatus(id,"retired",reason);
        devices.disableCredentials(id);
        catalog.event(id,device.fieldId(),"device_retired","设备退役",actor.name(),null);
        events.publishEvent(new StatusChanged(id));
        return get(id);
    }

    @Transactional
    public PatrolDevice reactivate(long id, IotAccess.Actor actor) {
        devices.lockRegistry();
        devices.lockDevice(id);
        var device = get(id);
        actor.checkField(device.fieldId());
        if (!"retired".equals(device.status())) throw conflict("仅可恢复已退役设备");
        devices.disableCredentials(id);
        devices.reactivate(id, "inactive");
        catalog.event(id, device.fieldId(), "device_reactivated", "恢复退役设备", actor.name(), null);
        events.publishEvent(new StatusChanged(id));
        return get(id);
    }

    @Transactional
    public void purge(long id, IotAccess.Actor actor) {
        devices.lockRegistry();
        devices.lockDevice(id);
        var device = get(id);
        actor.checkField(device.fieldId());
        if ("simulated".equals(device.accessMode())) {
            devices.simulationFields(id).forEach(actor::checkField);
            devices.setStatus(id, "inactive", null);
            devices.clearSimulatedPatrol(id);
        } else {
            if (devices.hasProtectedHistory(id)) {
                throw conflict("真实设备已有飞行历史或已完成维保，请使用退役保留历史档案");
            }
            if (devices.hasActiveReferences(id)) throw conflict("设备关联在用任务或子设备，请先解除关联或退役");
        }
        devices.purge(id);
    }

    @Transactional
    public int batchLifecycle(List<Long> ids, String action, IotAccess.Actor actor) {
        devices.lockRegistry();
        var selection = ids.stream().distinct().sorted().toList();
        for (long id : selection) {
            devices.lockDevice(id);
            actor.checkField(get(id).fieldId());
        }
        for (long id : selection) {
            switch (action) {
                case "enable" -> setStatus(id, "active", actor.name());
                case "disable" -> setStatus(id, "inactive", actor.name());
                case "retire" -> retire(id, null, false, actor);
                case "purge", "purge_simulated" -> {
                    if (!"simulated".equals(get(id).accessMode())) throw conflict("批量彻底删除仅支持模拟设备");
                    purge(id, actor);
                }
                default -> throw bad("不支持的设备操作");
            }
        }
        return selection.size();
    }

    @Transactional
    public int clearSimulators(long fieldId, IotAccess.Actor actor) {
        actor.require(IotAccess.Role.ADMIN);
        actor.checkField(fieldId);
        devices.lockRegistry();
        if (!patrol.fieldExists(fieldId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "地块不存在");
        return batchLifecycle(devices.simulatorIds(fieldId), "purge_simulated", actor);
    }

    Page<Maintenance> maintenance(long id, Pageable page) {
        get(id);
        return devices.maintenance(id, page);
    }

    @Transactional
    public Maintenance saveMaintenance(long id, Long order, MaintenanceInput input, IotAccess.Actor actor) {
        devices.lockRegistry();
        var device=get(id);
        actor.checkField(device.fieldId());
        if ("simulated".equals(device.accessMode())) actor.require(IotAccess.Role.ADMIN);
        mutable(device);
        if (input.syncDeviceMaintenance() && !"in_progress".equals(input.status())) {
            throw bad("仅进行中的工单可同步设备维护状态");
        }
        var previous=order==null?null:devices.maintenanceById(order);
        if (previous!=null) {
            if(previous.deviceId()!=id) throw bad("工单与设备不匹配");
            var allowed=switch(previous.status()) {
                case "planned" -> List.of("planned","in_progress","cancelled");
                case "in_progress" -> List.of("in_progress","completed","cancelled");
                default -> List.<String>of();
            };
            if(!allowed.contains(input.status())) throw conflict("当前工单状态不可执行此操作");
            if("completed".equals(input.status()) && (input.resolution()==null || input.resolution().isBlank())) {
                throw bad("请填写工单处理结果");
            }
        }
        if (!"completed".equals(input.status()) && input.completedAt() != null) {
            throw bad("完成时间只适用于已完成的维护记录");
        }
        Instant completed = "completed".equals(input.status())
                ? Objects.requireNonNullElseGet(input.completedAt(), Instant::now) : null;
        Instant start=input.startedAt();
        if(previous!=null && previous.startedAt()!=null) start=previous.startedAt();
        if(start==null && "in_progress".equals(input.status())) start=Instant.now();
        if (completed != null && start != null && completed.isBefore(start)) {
            throw bad("维护完成时间必须晚于或等于开始时间");
        }
        if (input.nextMaintenanceAt() != null && completed != null && input.nextMaintenanceAt().isBefore(completed)) {
            throw bad("下次维护时间必须晚于或等于完成时间");
        }
        Instant next=input.nextMaintenanceAt();
        if (next==null && completed!=null && device.maintenanceIntervalDays()>0) {
            next=completed.plus(device.maintenanceIntervalDays(),java.time.temporal.ChronoUnit.DAYS);
        }
        var work=devices.saveMaintenance(id,order,input,start,completed,next);
        if (input.syncDeviceMaintenance() && !"maintenance".equals(device.status())) {
            setStatus(id,"maintenance",actor.name());
        }
        var audit=json.createObjectNode().put("workOrderId",work.id()).put("status",work.status()).put("priority",work.priority());
        if (previous!=null) audit.put("previousStatus",previous.status());
        catalog.event(id,device.fieldId(),order==null?"maintenance_created":"maintenance_updated",
                order==null?"登记维护工单":"更新维护工单",actor.name(),audit);
        return work;
    }

    @Transactional
    public Maintenance completeInspection(long id,IotAccess.Actor actor) {
        actor.require(IotAccess.Role.OPERATOR);
        if ("simulated".equals(get(id).accessMode())) actor.require(IotAccess.Role.ADMIN);
        Instant now=Instant.now();
        return saveMaintenance(id,null,new MaintenanceInput("inspection","completed","例行巡检清洁",
                actor.name(),now,now,null,"normal",null,null,"完成外观检查、清洁及连接状态复核",false),actor);
    }

    @org.springframework.scheduling.annotation.Scheduled(initialDelay=5000,fixedDelay=3600000)
    void reviewMaintenance() {
        devices.recordOverdueMaintenance();
    }

    long maintenanceDevice(long order) { return devices.maintenanceById(order).deviceId(); }

    PatrolDevice requireDrone(Long id, long fieldId, boolean requiresDock) {
        return requireDrone(id,fieldId,requiresDock,true);
    }

    PatrolDevice requireDrone(Long id, long fieldId, boolean requiresDock, boolean requireOnline) {
        if (id == null) {
            throw conflict("历史任务须先核对并绑定已登记的无人机");
        }
        PatrolDevice drone = get(id);
        if (!enabledDrone(drone)) {
            throw conflict("请选择已启用的无人机，停用、维护中和退役设备不可下发");
        }
        if (!belongsTo(drone,fieldId)) {
            throw conflict("无人机绑定的地块与巡田地块不一致");
        }
        if (requireOnline && !isOnline(drone)) {
            throw conflict("无人机离线，请等待设备上报");
        }
        if (requiresDock) {
            if ("simulated".equals(drone.accessMode())) throw conflict("模拟巡田无需配置实机机库");
            if (drone.parentDeviceId() == null) {
                throw conflict("自动起降任务需要先绑定机库");
            }
            PatrolDevice dock = get(drone.parentDeviceId());
            if (!"active".equals(dock.status()) || !"real".equals(dock.accessMode()) || (requireOnline && !isOnline(dock))) {
                throw conflict("自动起降所需机库未启用或离线");
            }
            if (dock.fieldId() != null && dock.fieldId() != fieldId) {
                throw conflict("自动起降机库绑定的地块与巡田地块不一致");
            }
        }
        return drone;
    }

    java.util.Optional<Long> pickAvailableDroneId(long fieldId) {
        return devices.droneCandidates(fieldId).stream()
                .filter(drone -> enabledDrone(drone) && belongsTo(drone,fieldId) && isOnline(drone))
                .map(PatrolDevice::id).findFirst();
    }

    private boolean enabledDrone(PatrolDevice drone) {
        return "drone".equals(drone.deviceType()) && "active".equals(drone.status())
                && catalog.type(drone.deviceType()).enabled();
    }

    private static boolean belongsTo(PatrolDevice drone,long fieldId) {
        return drone.fieldId() == null || drone.fieldId() == fieldId;
    }

    PatrolDevice sensor(String serial) {
        return devices.find(serial, "sensor")
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "传感器未登记"));
    }

    Long activeSensorField(String serial) {
        PatrolDevice sensor = sensor(serial);
        if (!"active".equals(sensor.status()) || !"real".equals(sensor.accessMode())
                || !catalog.type(sensor.deviceType()).enabled()) {
            throw conflict("传感器当前未启用");
        }
        return sensor.fieldId();
    }

    // The same predicate is used by the writer before putting a reading into InfluxDB.
    public static boolean validSensorReport(JsonNode report, long fieldId) {
        for (String key : List.of("fieldId","field_id")) {
            if (report.has(key) && (!report.get(key).isIntegralNumber() || !report.get(key).canConvertToLong()
                    || report.get(key).longValue() != fieldId)) {
                return false;
            }
        }
        JsonNode timestamp = report.path("timestamp");
        if (!timestamp.isMissingNode() && !timestamp.isNull() && (!timestamp.isIntegralNumber() || !timestamp.canConvertToLong()
                || timestamp.longValue() <= 0 || timestamp.longValue() > 9223372036854L)) {
            return false;
        }
        JsonNode metrics = report.has("metrics") ? report.get("metrics") : report;
        return validTelemetry(report) && metrics.isObject() && METRICS.stream().anyMatch(metrics::has)
                && METRICS.stream().filter(metrics::has).map(metrics::get)
                        .allMatch(value -> value.isNumber() && Double.isFinite(value.doubleValue()));
    }

    PatrolDevice report(String type, String serial, JsonNode data) {
        PatrolDevice device = devices.find(serial,type).orElse(null);
        if (device == null || "retired".equals(device.status()) || !validTelemetry(data)) {
            return null;
        }
        boolean sensor = "sensor".equals(type);
        if (sensor && (!"active".equals(device.status()) || !validSensorReport(data, device.fieldId()))) {
            return null;
        }
        if (!devices.report(device.id(),type,device.fieldId(),data.toString(),sensor)) return null;
        publishStatus(device.id());
        return device;
    }

    @Scheduled(fixedDelayString = "${patrol.offline.scan-ms:5000}")
    void expireDevices() {
        Instant now = Instant.now();
        timeoutSeconds.forEach((type, seconds) -> devices.expire(type, now.minusSeconds(seconds)).forEach(this::publishStatus));
        devices.expireExtended().forEach(this::publishStatus);
    }

    public void publishStatus(long id) {
        events.publishEvent(new StatusChanged(id));
    }

    private boolean isOnline(PatrolDevice row) {
        long timeout = "simulated".equals(row.accessMode()) ? row.sampleIntervalSeconds() * 3L
                : timeoutSeconds.get(row.deviceType());
        return row.online() && row.lastSeenAt() != null
                && row.lastSeenAt().isAfter(Instant.now().minusSeconds(timeout));
    }

    public void preview(DeviceInput input) {
        var type = validateMetadata(input,null);
        validateConnection(input,type,null);
        if (devices.serialExists(input.deviceSn())) throw bad("设备序列号已登记");
    }

    private IotCatalog.DeviceType validateMetadata(DeviceInput input, Long id) {
        var type = catalog.type(input.deviceType());
        if (id == null && !type.enabled()) throw bad("设备类型已停用");
        if (input.capabilities() != null && !input.capabilities().isNull() && !input.capabilities().isObject()) {
            throw bad("设备能力必须是 JSON 对象");
        }
        if (("sensor".equals(input.deviceType()) || type.needsField()) && input.fieldId() == null) {
            throw bad("此类型设备必须绑定地块");
        }
        if (input.fieldId() != null && !patrol.fieldExists(input.fieldId())) {
            throw bad("绑定地块不存在");
        }
        if (input.parentDeviceId() != null) {
            if (!"drone".equals(input.deviceType())) {
                throw bad("只有无人机可绑定机库");
            }
            PatrolDevice parent = devices.find(input.parentDeviceId()).orElseThrow(() -> bad("关联机库不存在"));
            if (!"dock".equals(parent.deviceType()) || !"active".equals(parent.status())) {
                throw bad("请选择已启用的机库");
            }
            if (input.fieldId() != null && parent.fieldId() != null && !input.fieldId().equals(parent.fieldId())) {
                throw bad("无人机与机库必须绑定同一地块，或保持一方为共享设备");
            }
        }
        if (id != null && input.fieldId() != null) {
            if ("dock".equals(input.deviceType()) && devices.conflictsWithChildren(id,input.fieldId())) {
                throw bad("修改机库地块将与已绑定无人机的地块冲突");
            }
            if ("drone".equals(input.deviceType()) && devices.conflictsWithTasks(id,input.fieldId())) {
                throw conflict("修改无人机地块将与已启用任务冲突");
            }
        }
        return type;
    }

    private record Connection(String mode, String protocol, Integer interval, List<String> codes) {}

    private Connection validateConnection(DeviceInput input, IotCatalog.DeviceType type, PatrolDevice current) {
        String mode = Objects.requireNonNullElse(input.accessMode(),current == null ? "real" : current.accessMode());
        if (current != null && !mode.equals(current.accessMode())) throw bad("设备登记后不可切换真实／模拟来源");
        String protocol = Objects.requireNonNullElse(input.protocol(),
                current == null ? ("simulated".equals(mode) ? "simulator" : "mqtt") : current.protocol());
        if ("simulated".equals(mode) != "simulator".equals(protocol)) throw bad("模拟设备必须使用模拟协议");
        if (input.parentDeviceId() != null && !mode.equals(get(input.parentDeviceId()).accessMode())) {
            throw bad("无人机与机库须使用相同的接入来源");
        }
        Integer interval = input.sampleIntervalSeconds();
        if (interval == null && current != null) interval = current.sampleIntervalSeconds();
        if (interval == null) interval = "simulated".equals(mode) ? Integer.valueOf(60) : type.defaultSampleIntervalSeconds();
        List<String> codes = input.metricCodes();
        if (codes != null || current == null) codes = catalog.validateMetrics(codes == null ? type.suggestedMetrics() : codes);
        if ("simulated".equals(mode) && codes != null && codes.isEmpty()) throw bad("模拟设备至少需要一个指标");
        return new Connection(mode,protocol,interval,codes);
    }

    private void extend(long id, DeviceInput input, IotCatalog.DeviceType type, PatrolDevice current) {
        Connection connection = validateConnection(input,type,current);
        devices.setExtended(id,input,connection.mode(),connection.protocol(),connection.interval(),
                input.tags() == null ? null : json.valueToTree(input.tags().stream().map(String::strip).distinct().toList()).toString());
        if (connection.codes() != null) catalog.setCapabilities(id,connection.codes());
        if ("simulated".equals(connection.mode())) devices.ensureSimulator(id,connection.interval());
    }

    private static boolean validTelemetry(JsonNode data) {
        return data.isObject()
                && inRange(data.path("battery"),0,100)
                && inRange(data.path("lng"),-180,180)
                && inRange(data.path("lat"),-90,90)
                && inRange(data.path("altitude"),-999999,999999);
    }

    private static boolean inRange(JsonNode value, double min, double max) {
        return value.isMissingNode() || value.isNull()
                || (value.isNumber() && value.doubleValue() >= min && value.doubleValue() <= max);
    }

    private static void mutable(PatrolDevice device) {
        if ("retired".equals(device.status())) {
            throw conflict("已退役设备仅可查询");
        }
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
