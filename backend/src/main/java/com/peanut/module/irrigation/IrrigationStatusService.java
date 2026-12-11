package com.peanut.module.irrigation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
class IrrigationStatusService {
    private static final Set<String> PHASES = Set.of("idle", "pre_flush", "fertigating", "post_flush", "running",
            "paused", "fault", "done", "cancelled", "failed");
    private static final List<String> STAGES = List.of("pending", "pre_flush", "fertigating", "post_flush");
    private static final Set<String> TERMINAL = Set.of("done", "cancelled", "failed");
    private static final BigDecimal MAX_WATER = new BigDecimal("999999.99");

    private record Task(long id, String status, String stage, int progress, BigDecimal water) {}
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final IrrigationDeviceService devices;
    private final SimpMessagingTemplate messaging;
    private final Clock clock;
    private final org.springframework.context.ApplicationEventPublisher events;

    IrrigationStatusService(JdbcClient jdbc, ObjectMapper json, IrrigationDeviceService devices,
                            SimpMessagingTemplate messaging, Clock clock, org.springframework.context.ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.devices = devices;
        this.messaging = messaging;
        this.clock = clock;
        this.events = events;
    }

    @Transactional
    public boolean onStatusReceived(String serial, IrrigationProtocol.Receipt report, boolean simulated) {
        var now = clock.instant();
        if (!valid(report) || report.timestamp().isAfter(now.plusSeconds(30)) || report.timestamp().isBefore(now.minusSeconds(90))) return false;
        var target = devices.findReportDevice(serial, simulated);
        if (target.isEmpty()) return false;
        var device = target.get();
        var lastTimestamp = device.lastStatus().path("timestamp");
        if (lastTimestamp.isTextual() && !report.timestamp().isAfter(java.time.Instant.parse(lastTimestamp.textValue()))) return false;

        Task task = report.taskId() == null ? null : jdbc.sql("""
                SELECT id,status,stage_phase,progress_pct,actual_water_m3 FROM irrigation_task t
                WHERE id=:id AND device_id=:device AND field_id=:field AND is_simulated=:simulated
                    AND (scheduled_at IS NULL OR EXISTS (SELECT 1 FROM irrigation_event_log e
                        WHERE e.task_id=t.id AND e.event_type='task_dispatch_claimed')) FOR UPDATE OF t
                """).param("id", report.taskId()).param("device", device.id()).param("field", device.fieldId())
                .param("simulated", simulated).query((rs,n)->new Task(rs.getLong(1),rs.getString(2),rs.getString(3),
                        rs.getInt(4),rs.getBigDecimal(5))).optional().orElse(null);
        if (report.taskId() != null && (task == null || task.status() == null || TERMINAL.contains(task.status()))) return false;
        if (task == null && (report.stagePhase() != null || report.progressPct() != null
                || !Set.of("idle","running","fault").contains(report.phase()))) return false;
        if (task == null && !"fault".equals(report.phase()) && device.activeTask() != null &&
                Set.of("running","paused").contains(device.activeTask().path("status").asText())) {
            // A heartbeat without a task ID can only keep an executing controller online.
            jdbc.sql("UPDATE irrigation_device SET online=true, last_seen_at=:now, updated_at=:now WHERE id=:id")
                    .param("now",OffsetDateTime.ofInstant(now,ZoneOffset.UTC)).param("id",device.id()).update();
            if (!device.online()) devices.notifyChange(devices.find(device.id(),false));
            return true;
        }

        var valves = valves(device, report.zones());
        if (valves == null) return false;
        String phase = report.phase();
        String stage = report.stagePhase();
        if (task != null && stage == null) stage = STAGES.contains(phase) ? phase : task.stage();
        if (task != null && STAGES.contains(phase) && !phase.equals(stage)) return false;
        ObjectNode snapshot = device.lastStatus().isObject() ? ((ObjectNode)device.lastStatus()).deepCopy() : json.createObjectNode();
        snapshot.put("timestamp", report.timestamp().toString());
        snapshot.put("simulated", simulated);
        put(snapshot,"ecUsCm",report.ecUsCm());
        put(snapshot,"ph",report.ph());
        put(snapshot,"pressureKpa",report.pressureKpa());
        snapshot.put("totalFlowLmin",valves.stream().map(IrrigationProtocol.Valve::flowLmin).reduce(BigDecimal.ZERO, BigDecimal::add));
        if (task != null) {
            String state = state(phase,stage);
            if (state == null || !TERMINAL.contains(state) && STAGES.indexOf(stage) < STAGES.indexOf(task.stage())
                    || "paused".equals(task.status()) && "running".equals(state)) return false;
            int progress = report.progressPct() == null ? task.progress() : Math.min(99,report.progressPct());
            if ("done".equals(state)) progress = 100;
            if (progress < task.progress()) return false;
            BigDecimal water = report.totalWaterM3() == null ? task.water() : report.totalWaterM3().setScale(2,java.math.RoundingMode.HALF_UP);
            if (water != null && task.water() != null && water.compareTo(task.water()) < 0) return false;
            boolean finished = TERMINAL.contains(state);
            if (finished) stage = state;
            if (finished && valves.stream().anyMatch(IrrigationProtocol.Valve::valve)) return false;
            String failure = "failed".equals(state) ? report.failureReason() == null ? "控制器报告运行异常"
                    : report.failureReason().substring(0,Math.min(report.failureReason().length(),2000)) : null;
            jdbc.sql("""
                    UPDATE irrigation_task SET status=:status,stage_phase=:stage,progress_pct=:progress,
                        actual_water_m3=:water,last_status_at=:at,
                        actual_fertilizer=COALESCE(CAST(:fertilizer AS jsonb),actual_fertilizer),
                        started_at=CASE WHEN :status IN ('running','paused','done') THEN COALESCE(started_at,:at) ELSE started_at END,
                        finished_at=CASE WHEN :finished THEN :at ELSE finished_at END,failure_reason=:failure
                    WHERE id=:id
                    """).param("status",state).param("stage",stage).param("progress",progress).param("water",water)
                    .param("at",OffsetDateTime.ofInstant(report.timestamp(),ZoneOffset.UTC)).param("finished",finished)
                    .param("fertilizer",report.actualFertilizer() == null || report.actualFertilizer().isNull() ? null : devices.encode(report.actualFertilizer()))
                    .param("failure",failure).param("id",task.id()).update();
            if (!state.equals(task.status()) || !stage.equals(task.stage())) {
                devices.audit(device,task.id(),"task_" + state,"水肥作业状态更新",null,
                        Map.of("phase",stage,"progressPct",progress,"simulated",simulated));
            }
            if ("done".equals(state)) events.publishEvent(new IrrigationCompletion.Finished(task.id()));
            if (finished) snapshot.putNull("activeTaskId");
            else snapshot.put("activeTaskId",task.id());
            snapshot.put("taskId",task.id()).put("taskStatus",state).put("stagePhase",stage).put("progressPct",progress);
            put(snapshot,"totalWaterM3",water);
            phase = "failed".equals(state) ? "fault" : finished ? "idle" : phase;
        }
        jdbc.sql("""
                UPDATE irrigation_device SET online=true,current_phase=:phase,valve_states=CAST(:valves AS jsonb),
                    last_status=CAST(:status AS jsonb),last_seen_at=:now,updated_at=:now WHERE id=:id
                """).param("phase",phase).param("valves",devices.encode(valves)).param("status",devices.encode(snapshot))
                .param("now",OffsetDateTime.ofInstant(now,ZoneOffset.UTC)).param("id",device.id()).update();
        devices.notifyChange(devices.find(device.id(),false));
        return true;
    }

    private static String state(String phase, String stage) {
        if ("fault".equals(phase) || "failed".equals(phase) || "failed".equals(stage)) return "failed";
        if (TERMINAL.contains(phase)) return phase;
        if (TERMINAL.contains(stage)) return stage;
        if ("paused".equals(phase)) return "paused";
        if (Set.of("running","pre_flush","fertigating","post_flush").contains(phase)) return "running";
        return null;
    }

    private static boolean valid(IrrigationProtocol.Receipt report) {
        return report != null && report.timestamp() != null && report.phase() != null && PHASES.contains(report.phase())
                && (report.stagePhase() == null || STAGES.contains(report.stagePhase()) || TERMINAL.contains(report.stagePhase()))
                && (report.progressPct() == null || report.progressPct() >= 0 && report.progressPct() <= 100)
                && (report.taskId() == null || report.taskId() > 0)
                && (report.totalWaterM3() == null || report.totalWaterM3().signum() >= 0 && report.totalWaterM3().compareTo(MAX_WATER) <= 0)
                && (report.ph() == null || report.ph().signum() >= 0 && report.ph().compareTo(BigDecimal.valueOf(14)) <= 0)
                && (report.ecUsCm() == null || report.ecUsCm().signum() >= 0)
                && (report.pressureKpa() == null || report.pressureKpa().signum() >= 0)
                && (report.actualFertilizer() == null || report.actualFertilizer().isNull() || report.actualFertilizer().isObject());
    }

    private List<IrrigationProtocol.Valve> valves(IrrigationDeviceService.Device device, List<IrrigationProtocol.Valve> changes) {
        List<IrrigationProtocol.Valve> previous = json.convertValue(device.valveStates(),new TypeReference<>() {});
        if (changes == null) return previous;
        Map<Integer,IrrigationProtocol.Valve> byId = new HashMap<>();
        for (var valve : changes) {
            if (valve == null || valve.id() < 1 || valve.id() > device.zoneCount() || valve.flowLmin() == null
                    || valve.flowLmin().signum() < 0 || !valve.valve() && valve.flowLmin().signum() != 0
                    || byId.putIfAbsent(valve.id(), valve) != null) return null;
        }
        var result = new ArrayList<IrrigationProtocol.Valve>();
        for (var valve : previous) {
            var change = byId.get(valve.id());
            result.add(change == null ? valve : new IrrigationProtocol.Valve(valve.id(),device.zoneNames().get(valve.id() - 1),
                    change.valve(),change.flowLmin()));
        }
        return result;
    }

    private static void put(ObjectNode node, String key, BigDecimal value) {
        if (value != null) node.put(key,value);
    }

    @Scheduled(fixedRate=15000)
    @Transactional
    public int expireOffline() {
        var ids = jdbc.sql("""
                UPDATE irrigation_device SET online=false,updated_at=:now WHERE online IS TRUE
                AND (last_seen_at IS NULL OR last_seen_at<:cutoff) RETURNING id
                """).param("now", OffsetDateTime.now(clock)).param("cutoff",OffsetDateTime.now(clock).minusSeconds(90))
                .query(Long.class).list();
        ids.forEach(id -> devices.notifyChange(devices.find(id,false)));
        return ids.size();
    }

    @TransactionalEventListener
    public void broadcast(IrrigationDeviceService.DeviceChange change) {
        messaging.convertAndSend("/topic/field/" + change.fieldId() + "/status",change);
    }
}
