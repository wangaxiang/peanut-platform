package com.peanut.module.irrigation;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
class IrrigationSimulator {
    private static final Logger LOG = LoggerFactory.getLogger(IrrigationSimulator.class);
    private static final long RUN_MILLIS = 13000;

    private static final class Run {
        final IrrigationProtocol.Command command;
        final Instant start;
        boolean paused;
        int lastProgress = -1;
        String lastStage;
        BigDecimal water = BigDecimal.ZERO;
        Instant nextReport;
        Run(IrrigationProtocol.Command command, Instant start) {
            this.command = command;
            this.start = start;
            this.nextReport = start;
        }
    }

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        var worker = new Thread(r,"irrigation-simulator");
        worker.setDaemon(true);
        return worker;
    });
    private final IrrigationDeviceService devices;
    private final IrrigationStatusService status;
    private final ObjectMapper json;
    private final Clock clock;
    private final ConcurrentLinkedQueue<IrrigationMqtt.SimulatedCommand> commands = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> newDevices = new ConcurrentLinkedQueue<>();
    private final Map<Long,Run> runs = new HashMap<>();
    private final Map<Long,Map<Integer,Instant>> manualValves = new HashMap<>();
    private final Map<Long,Instant> lastReports = new HashMap<>();
    private Instant nextHeartbeat = Instant.MIN;

    IrrigationSimulator(IrrigationDeviceService devices, IrrigationStatusService status, ObjectMapper json, Clock clock) {
        this.devices = devices;
        this.status = status;
        this.json = json;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        scheduler.scheduleWithFixedDelay(() -> {
            try { tick(); }
            catch (RuntimeException failure) { LOG.error("Irrigation simulator tick failed",failure); }
        }, 0, 150, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdown() { scheduler.shutdownNow(); }

    @TransactionalEventListener
    public void enqueue(IrrigationMqtt.SimulatedCommand command) { commands.add(command); }

    @TransactionalEventListener
    public void registered(IrrigationDeviceService.SimulationReady ready) { newDevices.add(ready.id()); }

    void tick() {
        Instant now = clock.instant();
        for (var next = commands.peek(); next != null; next = commands.peek()) {
            apply(devices.find(next.deviceId(),false),next.command(),now);
            commands.remove();
        }
        for (Long id; (id = newDevices.poll()) != null;) {
            var device = devices.find(id,false);
            if (enabled(device) && !runs.containsKey(id)) heartbeat(device,now);
        }
        for (var entry : new ArrayList<>(runs.entrySet())) {
            var device = devices.find(entry.getKey(),false);
            if (!enabled(device)) runs.remove(entry.getKey());
            else advance(device,entry.getValue(),now);
        }
        for (var entry : new ArrayList<>(manualValves.entrySet())) {
            if (entry.getValue().values().removeIf(expires -> !expires.isAfter(now))) {
                manualStatus(devices.find(entry.getKey(),false),now,entry.getValue().keySet());
            }
            if (entry.getValue().isEmpty()) manualValves.remove(entry.getKey());
        }
        if (!now.isBefore(nextHeartbeat)) {
            var active = devices.simulatedDevices();
            var ids = new HashSet<Long>();
            for (var device : active) {
                ids.add(device.id());
                if (!runs.containsKey(device.id())) heartbeat(device,now);
            }
            lastReports.keySet().retainAll(ids);
            manualValves.keySet().retainAll(ids);
            nextHeartbeat = now.plusSeconds(15);
        }
    }

    private void apply(IrrigationDeviceService.Device device, IrrigationProtocol.Command command, Instant now) {
        if (!enabled(device)) return;
        switch (command.action()) {
            case "start" -> {
                if (!runs.containsKey(device.id()) && device.activeTask() != null
                        && device.activeTask().path("id").asLong() == command.taskId()) {
                    var run = new Run(command,now);
                    runs.put(device.id(),run);
                    advance(device,run,now);
                }
            }
            case "pause" -> {
                var run = runs.get(device.id());
                if (run != null && java.util.Objects.equals(run.command.taskId(),command.taskId())) {
                    if (report(device,now,command.taskId(),"paused",run.lastStage,Math.max(0,run.lastProgress),
                            Set.of(),run.water,null)) {
                        run.paused = true;
                        run.nextReport = now.plusSeconds(15);
                    }
                }
            }
            case "stop","emergency_stop" -> {
                if (device.activeTask() == null && command.taskId() != null) return;
                manualValves.remove(device.id());
                if (report(device,now,command.taskId(),"idle",command.taskId() == null ? null : "cancelled",
                        null,Set.of(),null,null)) runs.remove(device.id());
            }
            case "valve_control" -> {
                if (runs.containsKey(device.id()) || device.activeTask() != null) return;
                var states = manualValves.computeIfAbsent(device.id(), id -> new HashMap<>());
                for (int zone : command.zones()) {
                    if (Boolean.TRUE.equals(command.valve())) states.put(zone,now.plusSeconds(command.durationMin() * 60L));
                    else states.remove(zone);
                }
                manualStatus(device,now,states.keySet());
                if (states.isEmpty()) manualValves.remove(device.id());
            }
            default -> throw new IllegalArgumentException("Unknown simulation action: " + command.action());
        }
    }

    private void advance(IrrigationDeviceService.Device device, Run run, Instant now) {
        if (device.activeTask() == null || device.activeTask().path("id").asLong() != run.command.taskId()) {
            runs.remove(device.id());
            return;
        }
        int elapsedProgress = (int)Math.min(100,java.time.Duration.between(run.start, now).toMillis() * 100 / RUN_MILLIS);
        int progress = run.paused ? run.lastProgress : Math.max(0,elapsedProgress);
        boolean fertilizer = "fertigation".equals(run.command.mode());
        String stage = run.paused ? run.lastStage : progress >= 100 ? "done" : !fertilizer ? "pending"
                : progress < 20 ? "pre_flush" : progress < 85 ? "fertigating" : "post_flush";
        if (now.isBefore(run.nextReport) && stage.equals(run.lastStage)) return;
        if ("fertigating".equals(stage) && "pre_flush".equals(run.lastStage)) progress = 20;
        if ("post_flush".equals(stage) && "fertigating".equals(run.lastStage)) progress = 85;
        boolean done = "done".equals(stage);
        var water = device.maxFlowLmin().multiply(BigDecimal.valueOf(run.command.zones().size()))
                .multiply(BigDecimal.valueOf(run.command.durationMin())).min(BigDecimal.valueOf(999999990))
                .multiply(BigDecimal.valueOf(progress)).movePointLeft(5).setScale(2,RoundingMode.HALF_UP);
        if (report(device,now,run.command.taskId(),run.paused ? "paused" : done ? "idle" : fertilizer ? stage : "running",
                stage,progress,run.paused || done ? Set.of() : Set.copyOf(run.command.zones()),water,
                done ? run.command.fertilizerConfig() : null)) {
            run.lastProgress = progress;
            run.lastStage = stage;
            run.water = water;
            run.nextReport = now.plusMillis(run.paused ? 15000 : 1000);
            if (done) runs.remove(device.id());
        }
    }

    private void heartbeat(IrrigationDeviceService.Device device, Instant now) {
        // The runner owns active task reports. Idle heartbeats must not overwrite another runner's state.
        if (!enabled(device) || device.activeTask() != null) return;
        var manual = manualValves.get(device.id());
        if (manual == null && device.valvesOpen()) return;
        manualStatus(device,now,manual == null ? Set.of() : manual.keySet());
    }

    private void manualStatus(IrrigationDeviceService.Device device, Instant now, Set<Integer> open) {
        if (enabled(device)) report(device,now,null,open.isEmpty() ? "idle" : "running",null,null,open,null,null);
    }

    private boolean report(IrrigationDeviceService.Device device, Instant now, Long taskId, String phase,
                           String stage, Integer progress, Set<Integer> open, BigDecimal water,
                           IrrigationProtocol.Fertilizer actual) {
        Instant previous = lastReports.getOrDefault(device.id(),Instant.MIN);
        Instant timestamp = now.isAfter(previous) ? now : previous.plusNanos(1);
        List<IrrigationProtocol.Valve> valves = new ArrayList<>();
        for (int i = 1; i <= device.zoneCount(); i++) {
            valves.add(new IrrigationProtocol.Valve(i,device.zoneNames().get(i - 1),open.contains(i),
                    open.contains(i) ? device.maxFlowLmin() : BigDecimal.ZERO));
        }
        boolean applied = status.onStatusReceived(device.deviceSn(),new IrrigationProtocol.Receipt(taskId,phase,stage,progress,
                valves,water,BigDecimal.valueOf("fertigating".equals(phase) ? 1250 : 240),new BigDecimal("6.7"),
                BigDecimal.valueOf(open.isEmpty() ? 0 : 118),timestamp,null,
                actual == null ? null : json.valueToTree(actual)),true);
        if (applied) lastReports.put(device.id(),timestamp);
        return applied;
    }

    private static boolean enabled(IrrigationDeviceService.Device device) {
        return device.simulated() && "active".equals(device.status());
    }
}
