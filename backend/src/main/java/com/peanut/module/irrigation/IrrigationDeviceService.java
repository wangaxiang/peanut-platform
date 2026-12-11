package com.peanut.module.irrigation;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.field.FieldService;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class IrrigationDeviceService {
    private static final BigDecimal DEFAULT_FLOW = new BigDecimal("60.00");
    private static final String SELECT = """
            SELECT d.*, (
                SELECT jsonb_build_object('id', t.id, 'status', t.status, 'mode', t.mode,
                    'stagePhase', t.stage_phase, 'progressPct', t.progress_pct,
                    'zoneIds', t.zone_ids, 'durationMin', t.duration_min, 'actualWaterM3', t.actual_water_m3,
                    'waterAmountM3', t.water_amount_m3, 'startedAt', t.started_at, 'isSimulated', t.is_simulated)
                FROM irrigation_task t WHERE t.device_id=d.id AND (t.status IN ('running','paused') OR t.status='pending'
                    AND (t.scheduled_at IS NULL OR EXISTS (
                        SELECT 1 FROM irrigation_event_log c WHERE c.task_id=t.id AND c.event_type='task_dispatch_claimed')))
                ORDER BY t.id DESC LIMIT 1
            ) AS active_task FROM irrigation_device d
            """;

    record Device(long id, long fieldId, String deviceSn, String deviceName, String accessMode, int zoneCount,
                  List<String> zoneNames, BigDecimal maxFlowLmin, String status, boolean online, String currentPhase,
                  JsonNode valveStates, JsonNode lastStatus, JsonNode activeTask, String remark,
                  OffsetDateTime lastSeenAt, OffsetDateTime retiredAt, OffsetDateTime updatedAt) {
        boolean simulated() { return "simulated".equals(accessMode); }
        boolean valvesOpen() {
            for (var valve : valveStates) if (valve.path("valve").asBoolean()) return true;
            return false;
        }
    }
    record Credentials(String username, String clientId, String password) {}
    record Registration(@JsonUnwrapped Device device, Credentials mqttCredentials) {}
    record SimulationReady(long id) {}
    record DeviceChange(long fieldId, long deviceId, boolean online, String phase,
                        JsonNode valves, JsonNode status, JsonNode activeTask, boolean simulated) {
        public String getType() { return "irrigation_status"; }
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final FieldService fields;
    private final IrrigationAccess access;
    private final ApplicationEventPublisher events;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();

    IrrigationDeviceService(JdbcClient jdbc, ObjectMapper json, FieldService fields, IrrigationAccess access,
                            ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.fields = fields;
        this.access = access;
        this.events = events;
    }

    List<Device> list(HttpServletRequest request, Long fieldId) {
        var scope = access.scope(request, fieldId);
        if (scope != null && scope.isEmpty()) return List.of();
        var query = jdbc.sql(SELECT + (scope == null ? "" : " WHERE d.field_id IN (:fields)") + " ORDER BY d.id DESC");
        if (scope != null) query.param("fields", scope);
        return query.query(this::read).list();
    }

    Device detail(HttpServletRequest request, long id) {
        Device device = find(id, false);
        access.check(request, device.fieldId(), false);
        return device;
    }

    @Transactional
    Registration register(HttpServletRequest request, IrrigationDeviceController.Create input) {
        access.check(request, input.fieldId(), true);
        requireField(input.fieldId());
        String mode = input.accessMode() == null ? "real" : input.accessMode();
        if (serialInUseByPatrol(input.deviceSn())) throw conflict("该序列号已被巡田设备使用");
        int count = input.zoneCount() == null ? 1 : input.zoneCount();
        byte[] secret = new byte[32];
        Credentials credentials = null;
        if ("real".equals(mode)) {
            random.nextBytes(secret);
            credentials = new Credentials(input.deviceSn(), "peanut-device-" + input.deviceSn(),
                    Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
        }
        Device device = insert(input.fieldId(), input.deviceSn(), input.deviceName(), mode, count,
                names(input.zoneNames(), count), input.maxFlowLmin(), input.remark(), credentials);
        audit(device, null, "device_registered", "登记水肥控制器", access.actor(request), Map.of("simulated", device.simulated()));
        if (device.simulated()) events.publishEvent(new SimulationReady(device.id()));
        return new Registration(device, credentials);
    }

    @Transactional
    Device demo(HttpServletRequest request, long fieldId) {
        access.check(request, fieldId, true);
        jdbc.sql("SELECT id FROM field WHERE id=:id FOR UPDATE").param("id", fieldId)
                .query(Long.class).optional().orElseThrow(() -> missing("地块不存在"));
        var existing = jdbc.sql(SELECT + """
                WHERE d.field_id=:id AND d.access_mode='simulated' AND d.status <> 'retired'
                ORDER BY d.id LIMIT 1
                """).param("id", fieldId).query(this::read).optional();
        if (existing.isPresent()) return existing.get();
        Device device = insert(fieldId, "sim-irrigation-" + UUID.randomUUID(), "模拟水肥一体机", "simulated", 4,
                List.of("1#东区", "2#西区", "3#南区", "4#北区"), DEFAULT_FLOW, null, null);
        audit(device, null, "device_registered", "登记模拟水肥控制器", access.actor(request), Map.of("simulated", true));
        events.publishEvent(new SimulationReady(device.id()));
        return device;
    }

    private Device insert(long field, String serial, String name, String mode, int count, List<String> names,
                          BigDecimal flow, String remark, Credentials credentials) {
        try {
            long id = jdbc.sql("""
                    INSERT INTO irrigation_device(field_id,device_sn,device_name,access_mode,zone_count,zone_names,
                        max_flow_lmin,valve_states,online,remark,mqtt_secret_hash)
                    VALUES (:field,:sn,:name,:mode,:count,CAST(:names AS jsonb),:flow,CAST(:valves AS jsonb),false,:remark,:hash)
                    RETURNING id
                    """).param("field", field).param("sn", serial).param("name", name).param("mode", mode)
                    .param("count", count).param("names", encode(names)).param("flow", flow == null ? DEFAULT_FLOW : flow)
                    .param("valves", encode(closedValves(names))).param("remark", remark)
                    .param("hash", credentials == null ? null : passwords.encode(credentials.password())).query(Long.class).single();
            return find(id, false);
        } catch (DuplicateKeyException duplicate) {
            throw conflict("设备序列号已存在");
        }
    }

    @Transactional
    Device update(HttpServletRequest request, long id, IrrigationDeviceController.Edit input) {
        Device previous = find(id, true);
        access.check(request, previous.fieldId(), true);
        if ("retired".equals(previous.status())) throw conflict("已退役的控制器不可编辑");
        long field = input.fieldId() == null ? previous.fieldId() : input.fieldId();
        access.check(request, field, true);
        requireField(field);
        int count = input.zoneCount() == null ? previous.zoneCount() : input.zoneCount();
        String status = input.status() == null ? previous.status() : input.status();
        boolean topologyChanged = field != previous.fieldId() || count != previous.zoneCount();
        if (topologyChanged || !status.equals(previous.status())) ensureIdle(previous);
        List<String> names = input.zoneNames() != null ? names(input.zoneNames(), count)
                : count == previous.zoneCount() ? previous.zoneNames()
                : IntStream.range(0, count).mapToObj(i -> i < previous.zoneNames().size()
                        ? previous.zoneNames().get(i) : defaultName(i + 1)).toList();
        Object valves = topologyChanged ? closedValves(names) : renamedValves(previous, names);
        jdbc.sql("""
                UPDATE irrigation_device SET field_id=:field,device_name=:name,zone_count=:count,zone_names=CAST(:names AS jsonb),
                    status=:status, max_flow_lmin=:flow, remark=:remark, updated_at=now(),valve_states=CAST(:valves AS jsonb),
                    online=CASE WHEN :reset THEN false ELSE online END,
                    current_phase=CASE WHEN :reset THEN 'idle' ELSE current_phase END,
                    last_status=CASE WHEN :reset THEN '{}'::jsonb ELSE last_status END
                WHERE id=:id
                """).param("field", field).param("name", input.deviceName() == null ? previous.deviceName() : input.deviceName())
                .param("count", count).param("names", encode(names)).param("status", status)
                .param("flow", input.maxFlowLmin() == null ? previous.maxFlowLmin() : input.maxFlowLmin())
                .param("remark", input.remark() == null ? previous.remark() : input.remark())
                .param("reset", topologyChanged || !"active".equals(status)).param("valves", encode(valves)).param("id", id).update();
        Device device = find(id, false);
        audit(device, null,"device_updated", "更新水肥控制器", access.actor(request), Map.of("previousFieldId", previous.fieldId()));
        if (field != previous.fieldId()) events.publishEvent(new DeviceChange(previous.fieldId(), id, false, "idle",
                json.createArrayNode(), json.createObjectNode(), null, previous.simulated()));
        notifyChange(device);
        if (device.simulated() && "active".equals(status)) events.publishEvent(new SimulationReady(id));
        return device;
    }

    @Transactional
    void retire(HttpServletRequest request, long id) {
        Device previous = find(id, true);
        access.check(request, previous.fieldId(), true);
        if ("retired".equals(previous.status())) return;
        ensureIdle(previous);
        jdbc.sql("""
                UPDATE irrigation_device SET status='retired', online=false, retired_at=now(), updated_at=now(),
                    current_phase='idle', last_status='{}'::jsonb, mqtt_secret_hash=NULL WHERE id=:id
                """).param("id", id).update();
        Device device = find(id, false);
        audit(device, null,"device_retired", "退役水肥控制器", access.actor(request), Map.of());
        notifyChange(device);
    }

    boolean serialInUseByPatrol(String serial) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM patrol_device WHERE device_sn=:sn)")
                .param("sn", serial).query(Boolean.class).single();
    }

    public boolean authenticate(String username, String clientId, String password) {
        if (username == null || !username.matches(IrrigationProtocol.SERIAL) ||
                !("peanut-device-" + username).equals(clientId) || password == null || !password.matches("[A-Za-z0-9_-]{43}")) {
            return false;
        }
        return jdbc.sql("""
                SELECT mqtt_secret_hash FROM irrigation_device d
                WHERE device_sn=:sn AND access_mode='real' AND status='active' AND mqtt_secret_hash IS NOT NULL
                AND NOT EXISTS (SELECT 1 FROM patrol_device p WHERE p.device_sn=d.device_sn)
                """).param("sn", username).query(String.class).optional().filter(hash -> passwords.matches(password, hash)).isPresent();
    }

    List<Device> simulatedDevices() {
        return jdbc.sql(SELECT + " WHERE d.access_mode='simulated' AND d.status='active'").query(this::read).list();
    }

    Device find(long id, boolean lock) {
        return jdbc.sql(SELECT + " WHERE d.id=:id" + (lock ? " FOR UPDATE OF d" : ""))
                .param("id", id).query(this::read).optional().orElseThrow(() -> missing("水肥控制器不存在"));
    }

    java.util.Optional<Device> findReportDevice(String serial, boolean simulated) {
        return jdbc.sql(SELECT + """
                WHERE d.device_sn=:sn AND d.status='active' AND d.access_mode=:mode
                      AND (:simulated OR NOT EXISTS (SELECT 1 FROM patrol_device p WHERE p.device_sn=d.device_sn))
                FOR UPDATE OF d
                """).param("sn", serial).param("mode", simulated ? "simulated" : "real")
                .param("simulated", simulated).query(this::read).optional();
    }

    private Device read(ResultSet rs, int index) throws SQLException {
        int count = Math.max(1, rs.getInt("zone_count"));
        JsonNode configured = decode(rs.getString("zone_names"));
        var names = IntStream.rangeClosed(1, count).mapToObj(i -> configured.path(i - 1).asText(defaultName(i))).toList();
        JsonNode valves = decode(rs.getString("valve_states"));
        return new Device(rs.getLong("id"), rs.getLong("field_id"), rs.getString("device_sn"), rs.getString("device_name"),
                rs.getString("access_mode"), count, names, rs.getBigDecimal("max_flow_lmin"), rs.getString("status"),
                rs.getBoolean("online"), rs.getString("current_phase"), valves.isEmpty() ? json.valueToTree(closedValves(names)) : valves,
                decode(rs.getString("last_status")), decode(rs.getString("active_task")), rs.getString("remark"),
                rs.getObject("last_seen_at", OffsetDateTime.class), rs.getObject("retired_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private Object renamedValves(Device device, List<String> names) {
        return IntStream.rangeClosed(1, names.size()).mapToObj(i -> {
            for (var valve : device.valveStates()) if (valve.path("id").asInt() == i)
                return new IrrigationProtocol.Valve(i, names.get(i - 1), valve.path("valve").asBoolean(), valve.path("flowLmin").decimalValue());
            return new IrrigationProtocol.Valve(i, names.get(i - 1), false, BigDecimal.ZERO);
        }).toList();
    }

    static List<IrrigationProtocol.Valve> closedValves(List<String> names) {
        return IntStream.rangeClosed(1, names.size())
                .mapToObj(i -> new IrrigationProtocol.Valve(i, names.get(i - 1), false, BigDecimal.ZERO)).toList();
    }

    private static List<String> names(List<String> provided, int count) {
        if (provided == null || provided.isEmpty()) return IntStream.rangeClosed(1, count).mapToObj(IrrigationDeviceService::defaultName).toList();
        if (provided.size() != count || provided.stream().anyMatch(n -> n == null || n.isBlank() || n.strip().length() > 40)) {
            throw bad("分区名称数量须与分区数一致，每个名称最多 40 字");
        }
        return provided.stream().map(String::strip).toList();
    }

    private static String defaultName(int id) { return "分区 " + id; }

    private void requireField(long id) {
        if (!fields.exists(id)) throw missing("地块不存在");
    }

    private void ensureIdle(Device device) {
        if (find(device.id(),false).activeTask() != null || device.valvesOpen()) throw conflict("请先停止当前任务并关闭设备阀门");
    }

    void notifyChange(Device device) {
        events.publishEvent(new DeviceChange(device.fieldId(),device.id(),device.online(),device.currentPhase(),
                device.valveStates(),device.lastStatus(),device.activeTask(),device.simulated()));
    }

    void audit(Device device, Long taskId, String type, String summary, String actor, Object payload) {
        jdbc.sql("""
                INSERT INTO irrigation_event_log(field_id,device_id,task_id,event_type,summary,actor,payload)
                VALUES (:field,:device,:task,:type,:summary,:actor,CAST(:payload AS jsonb))
                """).param("field",device.fieldId()).param("device",device.id()).param("task",taskId)
                .param("type",type).param("summary",summary).param("actor",actor).param("payload",encode(payload)).update();
    }

    String encode(Object data) {
        try { return json.writeValueAsString(data); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Unable to serialize irrigation state", e); }
    }

    private JsonNode decode(String data) {
        if (data == null) return null;
        try { return json.readTree(data); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Unreadable irrigation state", e); }
    }

    static ResponseStatusException bad(String reason) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason); }
    static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT, reason); }
    static ResponseStatusException missing(String reason) { return new ResponseStatusException(HttpStatus.NOT_FOUND, reason); }
}
