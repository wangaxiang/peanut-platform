package com.peanut.module.patrol;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.peanut.module.iot.IotCatalog;
import com.peanut.module.iot.IotAccess;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PatrolService {
    private static final Logger LOG = LoggerFactory.getLogger(PatrolService.class);
    private final PatrolRepository repository;
    private final PatrolMqtt mqtt;
    private final ZoneId zone;
    private final PatrolDeviceRepository registry;
    private final PatrolDeviceService devices;
    private final TransactionTemplate transactions;
    private final IotCatalog catalog;
    private final PatrolDemo demo;

    PatrolService(PatrolRepository repository, PatrolMqtt mqtt, PatrolDeviceRepository registry,
            PatrolDeviceService devices, TransactionTemplate transactions, IotCatalog catalog, PatrolDemo demo,
            @Value("${patrol.zone}") String zone) {
        this.repository = repository;
        this.mqtt = mqtt;
        this.zone = ZoneId.of(zone);
        this.registry = registry;
        this.devices = devices;
        this.transactions = transactions;
        this.catalog = catalog;
        this.demo = demo;
    }

    public Optional<Long> pickAvailableDroneId(long fieldId) {
        return devices.pickAvailableDroneId(fieldId);
    }

    @Transactional
    public PatrolTask create(CreateTask input) {
        String cron = validateSchedule(input.scheduleCron(), input.scheduledAt());
        validateRoute(input.routeGeojson());
        if (!repository.fieldExists(input.fieldId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "地块不存在");
        }
        registry.lockRegistry();
        devices.requireDrone(input.droneDeviceId(), input.fieldId(), input.requiresDock(),false);
        return task(repository.insertTask(input, cron));
    }

    @Transactional
    public PatrolTask update(long id, UpdateTask input, IotAccess.Actor actor) {
        actor.require(IotAccess.Role.OPERATOR);
        registry.lockRegistry();
        var previous=task(id);
        actor.checkField(previous.fieldId());
        rejectRunningFlights(id);
        String cron = java.util.Objects.equals(input.scheduledAt(),previous.scheduledAt())
                && java.util.Objects.equals(input.scheduleCron(),previous.scheduleCron())
                ? previous.scheduleCron() : validateSchedule(input.scheduleCron(),input.scheduledAt());
        validateRoute(input.routeGeojson());
        devices.requireDrone(input.droneDeviceId(),previous.fieldId(),input.requiresDock(),false);
        repository.updateTask(id,input,cron);
        return task(id);
    }

    @Transactional
    public void delete(long id, IotAccess.Actor actor) {
        actor.require(IotAccess.Role.OPERATOR);
        registry.lockRegistry();
        actor.checkField(task(id).fieldId());
        rejectRunningFlights(id);
        repository.updateTask(id,"deleted");
    }

    private void rejectRunningFlights(long taskId) {
        if (repository.hasRunningFlight(taskId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"任务仍有待起飞或执行中的航班，请在航班结束后再修改或删除");
        }
    }

    @Transactional
    public PatrolTask setStatus(long id, String status) {
        registry.lockRegistry();
        PatrolTask task = task(id);
        if ("active".equals(status)) {
            devices.requireDrone(task.droneDeviceId(),task.fieldId(),task.requiresDock(),false);
        }
        if (!repository.updateTask(id, status)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "巡田任务不存在");
        }
        return task(id);
    }

    @Transactional
    public PatrolTask mapLegacyTask(long id, long droneId, String actor) {
        registry.lockRegistry();
        PatrolTask task = task(id);
        devices.requireDrone(droneId,task.fieldId(),task.requiresDock());
        if (!repository.mapLegacyTask(id,droneId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此任务无需映射或已关联无人机");
        }
        catalog.event(droneId, task.fieldId(), "legacy_patrol_binding", "已核对并绑定历史巡田任务", actor,
                JsonNodeFactory.instance.objectNode().put("taskId", id).put("originalSerial", task.droneSn()));
        return task(id);
    }

    @Transactional
    public PatrolFlight newFlight(long taskId) {
        registry.lockRegistry();
        PatrolTask task = task(taskId);
        devices.requireDrone(task.droneDeviceId(),task.fieldId(),task.requiresDock());
        return flight(repository.insertFlight(taskId, null).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.CONFLICT, "请先启用任务")));
    }

    public PatrolFlight trigger(long id) {
        Dispatch dispatch = transactions.execute(status -> claimDispatch(id));
        if (dispatch == null) {
            return flight(id);
        }
        try {
            if ("simulated".equals(dispatch.drone().accessMode())) {
                String image=demo.generate(dispatch.task().fieldId(),id);
                transactions.executeWithoutResult(status -> {
                    registry.lockRegistry();
                    repository.handleDroneReport(id,dispatch.drone().id(),dispatch.drone().deviceSn(),"done",image,null);
                    registry.setSimulatedFlight(dispatch.drone().id(),false,true);
                });
                return flight(id);
            }
            mqtt.publish(dispatch.task(), dispatch.drone().deviceSn(), id);
        } catch (Exception e) {
            if ("simulated".equals(dispatch.drone().accessMode())) {
                transactions.executeWithoutResult(status -> {
                    registry.lockRegistry();
                    repository.dispatchFailed(id,"演示影像生成失败");
                    registry.setSimulatedFlight(dispatch.drone().id(),false,false);
                });
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"演示影像生成失败，请重试",e);
            }
            repository.dispatchFailed(id,"MQTT 指令未确认，请查询设备状态");
            LOG.warn("MQTT dispatch failed for flight {}", id, e);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "MQTT 指令未确认，请查询设备状态");
        }
        repository.confirmDispatch(id);
        return flight(id);
    }

    private Dispatch claimDispatch(long id) {
        registry.lockRegistry();
        PatrolFlight flight = flight(id);
        if (!"pending".equals(flight.status())) {
            return null;
        }
        PatrolTask task = task(flight.taskId());
        PatrolDevice drone = devices.requireDrone(flight.droneDeviceId(),task.fieldId(),task.requiresDock());
        if ("real".equals(drone.accessMode()) && !mqtt.connected()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "MQTT 未连接，请稍后重试");
        }
        if (!repository.startFlight(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "仅启用任务的待起飞记录可下发");
        }
        if ("simulated".equals(drone.accessMode()) && !registry.setSimulatedFlight(drone.id(),true,false)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"模拟无人机正在执行巡田");
        }
        return new Dispatch(task,drone);
    }

    @Scheduled(fixedDelay = 5000)
    void schedule() {
        ZonedDateTime minute = ZonedDateTime.now(zone).truncatedTo(ChronoUnit.MINUTES);
        Instant slot = minute.toInstant();
        for (PatrolTask task : repository.activeTasks(slot)) {
            if (slot.equals(task.scheduledAt())) {
                createScheduledFlight(task,slot);
                continue;
            }
            if (task.scheduleCron() == null || (task.createdAt() != null && task.createdAt().isAfter(slot))) {
                continue;
            }
            try {
                if (PatrolCron.parse(task.scheduleCron()).matches(minute)) {
                    createScheduledFlight(task,slot);
                }
            } catch (IllegalArgumentException e) {
                LOG.warn("Ignoring invalid cron for patrol task {}", task.id());
            }
        }
        for (long id : repository.scheduledFlights(slot)) {
            try {
                trigger(id);
            } catch (ResponseStatusException e) {
                repository.failPendingFlight(id,e.getReason());
                LOG.debug("Scheduled flight {} could not be dispatched: {}", id, e.getReason());
            }
        }
    }

    private void createScheduledFlight(PatrolTask planned, Instant slot) {
        transactions.executeWithoutResult(status -> {
            registry.lockRegistry();
            repository.task(planned.id()).filter(task -> "active".equals(task.status())
                    && java.util.Objects.equals(task.scheduledAt(),planned.scheduledAt())
                    && java.util.Objects.equals(task.scheduleCron(),planned.scheduleCron()))
                    .ifPresent(task -> repository.insertFlight(task.id(),slot));
        });
    }

    PatrolFlight flight(long id) {
        return repository.flight(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "飞行记录不存在"));
    }

    PatrolTask task(long id) {
        return repository.task(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "巡田任务不存在"));
    }

    private static String validateSchedule(String cron, Instant scheduledAt) {
        boolean hasCron = cron != null && !cron.isBlank();
        if (hasCron && scheduledAt != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "单次日期和 cron 不可同时填写");
        }
        if (scheduledAt != null) {
            if (!scheduledAt.equals(scheduledAt.truncatedTo(ChronoUnit.MINUTES)) || !scheduledAt.isAfter(Instant.now())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择将来的执行时间，精确到分钟");
            }
            return null;
        }
        if (!hasCron) {
            return null;
        }
        try {
            PatrolCron.parse(cron);
            return String.join(" ", cron.strip().split("\\s+"));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cron 无效，请按分、时、日、月、星期填写，例如 0 6 * * *");
        }
    }

    private static void validateRoute(JsonNode route) {
        JsonNode features = route.path("features");
        if (!"FeatureCollection".equals(route.path("type").asText()) || !features.isArray()
                || features.size() < 2 || features.size() > 1000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "航线需包含 2 至 1000 个 GeoJSON 航点");
        }
        for (JsonNode item : features) {
            JsonNode geometry = item.path("geometry");
            JsonNode coordinates = geometry.path("coordinates");
            if (!"Feature".equals(item.path("type").asText()) || !"Point".equals(geometry.path("type").asText())
                    || !coordinates.isArray() || coordinates.size() < 2 || coordinates.size() > 3
                    || !validCoordinate(coordinates.get(0), 180) || !validCoordinate(coordinates.get(1), 90)
                    || (coordinates.size() == 3 && (!coordinates.get(2).isNumber()
                        || !Double.isFinite(coordinates.get(2).asDouble())))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "航线航点必须为有效的 GeoJSON Point");
            }
        }
    }

    private static boolean validCoordinate(JsonNode node, double maximum) {
        return node.isNumber() && Math.abs(node.asDouble()) <= maximum;
    }

    public record CreateTask(@NotNull @Positive Long fieldId, @NotBlank @Size(max = 100) String taskName,
            @Size(max = 50) String scheduleCron, Instant scheduledAt,
            @NotNull @Positive Long droneDeviceId, @Null String droneSn, boolean requiresDock, @NotNull JsonNode routeGeojson) {}

    record UpdateTask(@NotBlank @Size(max = 100) String taskName, @Size(max = 50) String scheduleCron,
            Instant scheduledAt, @NotNull @Positive Long droneDeviceId, boolean requiresDock, @NotNull JsonNode routeGeojson) {}

    private record Dispatch(PatrolTask task, PatrolDevice drone) {}
}
