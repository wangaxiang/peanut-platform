package com.peanut.module.patrol;

import static com.peanut.module.patrol.PatrolDeviceRequests.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PatrolDeviceRepository {
    private static final String COLUMNS = """
            SELECT d.*, f.name AS field_name, parent.device_name AS parent_name,
                   parent.device_sn AS parent_sn, parent.online AS parent_online, dtype.name AS device_type_name,
                   coalesce((SELECT jsonb_agg(m.metric_code ORDER BY m.metric_code) FROM iot_device_metric_capability m
                     JOIN iot_metric_definition definition ON definition.code=m.metric_code AND definition.enabled
                     WHERE m.device_id=d.id AND m.enabled),'[]') AS metric_codes, to_jsonb(d.device_tags) AS tags_json
            """;
    private static final String FROM = """
            FROM patrol_device d LEFT JOIN field f ON f.id=d.field_id
            LEFT JOIN patrol_device parent ON parent.id=d.parent_device_id
            JOIN iot_device_type dtype ON dtype.code=d.device_type WHERE true
            """;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    PatrolDeviceRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // Serializes metadata/relationship changes with creation and claiming of flights.
    void lockRegistry() {
        jdbc.sql("SELECT pg_advisory_xact_lock(742031105)").query((rs, n) -> true).single();
    }

    Optional<PatrolDevice> find(long id) {
        return jdbc.sql(COLUMNS + FROM + " AND d.id=:id").param("id", id).query(this::device).optional();
    }

    Optional<PatrolDevice> find(String sn, String type) {
        return jdbc.sql(COLUMNS + FROM + " AND d.device_sn=:sn AND d.device_type=:type")
                .param("sn", sn).param("type", type).query(this::device).optional();
    }

    List<PatrolDevice> findAll(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(COLUMNS+FROM+" AND d.id IN (:ids)").param("ids",ids).query(this::device).list();
    }

    List<PatrolDevice> droneCandidates(long fieldId) {
        return jdbc.sql(COLUMNS+FROM+"""
                 AND d.device_type='drone' AND (d.field_id=:field OR d.field_id IS NULL)
                 ORDER BY d.field_id NULLS LAST,d.id
                """).param("field",fieldId).query(this::device).list();
    }

    Page<PatrolDevice> list(String type, Long field, String status, Boolean online, String keyword,
            Long taskFieldId, String source, Long groupId, List<Long> allowedFields, Pageable page) {
        var where = new StringBuilder(FROM);
        var params = new LinkedHashMap<String, Object>();
        filter(where, params, "d.device_type", "type", type);
        filter(where, params, "d.field_id", "field", field);
        if ("in_use".equals(status)) where.append(" AND d.status <> 'retired'");
        else filter(where, params, "d.status", "status", status);
        filter(where, params, "d.online", "online", online);
        filter(where, params, "d.access_mode", "source", source);
        if (groupId != null) {
            where.append(" AND EXISTS(SELECT 1 FROM iot_device_group_member WHERE device_id=d.id AND group_id=:groupId)");
            params.put("groupId",groupId);
        }
        if (allowedFields != null) {
            if (allowedFields.isEmpty()) return Page.empty(page);
            where.append(" AND d.field_id IN (:allowedFields)");
            params.put("allowedFields",allowedFields);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (strpos(lower(d.device_name),lower(:keyword))>0 OR strpos(lower(d.device_sn),lower(:keyword))>0)");
            params.put("keyword", keyword.strip());
        }
        if (taskFieldId != null) {
            where.append(" AND d.device_type='drone' AND d.access_mode='real' AND dtype.enabled AND d.status='active' AND (d.field_id IS NULL OR d.field_id=:taskField)");
            params.put("taskField", taskFieldId);
        }
        String ordering = page.getSort().stream().filter(order -> List.of("createdAt","deviceName","deviceSn","lastSeenAt").contains(order.getProperty()))
                .map(order -> switch (order.getProperty()) {
                    case "deviceName" -> "d.device_name";
                    case "deviceSn" -> "d.device_sn";
                    case "lastSeenAt" -> "d.last_seen_at";
                    default -> "d.created_at";
                } + (order.isAscending() ? " ASC" : " DESC") + " NULLS LAST, ").findFirst().orElse("");
        var rows = jdbc.sql(COLUMNS + where + " ORDER BY " + ordering + "d.id DESC LIMIT :size OFFSET :offset").params(params)
                .param("size", page.getPageSize()).param("offset", page.getOffset()).query(this::device).list();
        long count = jdbc.sql("SELECT count(*) " + where).params(params).query(Long.class).single();
        return new PageImpl<>(rows, page, count);
    }

    private static void filter(StringBuilder where, Map<String,Object> params, String column, String key, Object value) {
        if (value != null) {
            where.append(" AND ").append(column).append("=:").append(key);
            params.put(key, value);
        }
    }

    Map<String, Totals> stats(List<Long> allowedFields) {
        var result = new LinkedHashMap<String, Totals>();
        for (String type : new String[]{"drone", "dock", "sensor"}) {
            result.put(type, new Totals(0,0,0,0));
        }
        if (allowedFields != null && allowedFields.isEmpty()) return result;
        var query=jdbc.sql("""
                SELECT device_type, count(*) AS total, count(*) FILTER (WHERE online) AS online,
                       count(*) FILTER (WHERE status='maintenance') AS maintenance
                FROM patrol_device WHERE status<>'retired'
                """ + (allowedFields == null ? "" : " AND field_id IN (:fields)") + " GROUP BY device_type ORDER BY device_type");
        if (allowedFields != null) query.param("fields",allowedFields);
        query.query((rs, n) -> {
                    long total = rs.getLong("total"), online = rs.getLong("online");
                    result.put(rs.getString("device_type"), new Totals(total, online, total-online, rs.getLong("maintenance")));
                    return true;
                }).list();
        return result;
    }

    Optional<Long> insert(DeviceInput input) {
        return jdbc.sql("""
                INSERT INTO patrol_device(device_type,device_sn,device_name,brand,model,field_id,parent_device_id,
                    capabilities,installed_at,remark,maintenance_interval_days,next_maintenance_at,altitude_m,current_phase)
                VALUES (:type,:sn,:name,:brand,:model,:field,:parent,CAST(:cap AS jsonb),coalesce(:installed,now()),:remark,
                    :maintenanceInterval,:nextMaintenance,CASE WHEN :simDrone THEN 0.0 END,
                    CASE WHEN :simDrone THEN '地面待命' END)
                ON CONFLICT (device_sn) DO NOTHING RETURNING id
                """).param("type", input.deviceType()).param("sn", input.deviceSn()).params(metadata(input))
                .param("simDrone","drone".equals(input.deviceType()) && "simulated".equals(input.accessMode()))
                .query(Long.class).optional();
    }

    boolean serialExists(String serial) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM patrol_device WHERE device_sn=:sn)")
                .param("sn",serial).query(Boolean.class).single();
    }

    void setExtended(long id, DeviceInput input, String accessMode, String protocol, Integer sample, String tags) {
        jdbc.sql("""
                UPDATE patrol_device SET access_mode=:mode,protocol=:protocol,sample_interval_seconds=:sample,
                    install_location=coalesce(:location,install_location),firmware_version=coalesce(:firmware,firmware_version),
                    longitude=coalesce(CAST(:lng AS numeric),longitude),latitude=coalesce(CAST(:lat AS numeric),latitude),
                    device_tags=CASE WHEN CAST(:tags AS jsonb) IS NULL THEN device_tags
                      ELSE ARRAY(SELECT jsonb_array_elements_text(CAST(:tags AS jsonb))) END
                WHERE id=:id
                """).param("id",id).param("mode",accessMode).param("protocol",protocol).param("sample",sample)
                .param("location",input.installLocation()).param("firmware",input.firmwareVersion())
                .param("lng",input.longitude()).param("lat",input.latitude()).param("tags",tags).update();
    }

    void ensureSimulator(long id, int interval) {
        jdbc.sql("""
                INSERT INTO iot_simulator_profile(device_id,sample_interval_seconds,run_id)
                VALUES (:id,:interval,:run)
                ON CONFLICT (device_id) DO UPDATE SET sample_interval_seconds=EXCLUDED.sample_interval_seconds
                """).param("id",id).param("interval",interval).param("run",java.util.UUID.randomUUID()).update();
    }

    void update(long id, DeviceInput input) {
        jdbc.sql("""
                UPDATE patrol_device SET device_name=:name,brand=:brand,model=:model,field_id=:field,
                    latest_metrics=CASE WHEN field_id IS DISTINCT FROM CAST(:field AS bigint) THEN '{}'::jsonb ELSE latest_metrics END,
                    last_telemetry_at=CASE WHEN field_id IS DISTINCT FROM CAST(:field AS bigint) THEN NULL ELSE last_telemetry_at END,
                    parent_device_id=:parent,capabilities=CAST(:cap AS jsonb),installed_at=coalesce(:installed,installed_at),
                    next_maintenance_at=CASE WHEN CAST(:nextMaintenance AS timestamptz) IS NOT NULL THEN :nextMaintenance
                       WHEN CAST(:maintenanceInterval AS integer) IS NOT NULL AND :maintenanceInterval<>maintenance_interval_days THEN
                         CASE WHEN :maintenanceInterval>0 THEN coalesce(last_maintenance_at,:installed,installed_at,created_at)
                            + :maintenanceInterval*interval '24 hours' END
                       ELSE next_maintenance_at END,
                    maintenance_interval_days=coalesce(:maintenanceInterval,maintenance_interval_days),
                    remark=:remark,updated_at=now() WHERE id=:id
                """).param("id", id).params(metadata(input)).update();
    }

    private static Map<String,Object> metadata(DeviceInput input) {
        var values = new LinkedHashMap<String,Object>();
        values.put("name", input.deviceName().strip());
        values.put("brand", input.brand());
        values.put("model", input.model());
        values.put("field", input.fieldId());
        values.put("parent", input.parentDeviceId());
        values.put("cap", input.capabilities() == null || input.capabilities().isNull() ? "{}" : input.capabilities().toString());
        values.put("installed", PatrolRepository.timestamp(input.installedAt()));
        values.put("remark", input.remark());
        values.put("maintenanceInterval",input.maintenanceIntervalDays());
        values.put("nextMaintenance",PatrolRepository.timestamp(input.nextMaintenanceAt()));
        return values;
    }

    void setStatus(long id, String status, String reason) {
        jdbc.sql("""
                UPDATE patrol_device SET status=:status, online=CASE
                    WHEN :status='retired' OR (access_mode='simulated' AND :status<>'active') THEN false ELSE online END,
                    retired_at=CASE WHEN :status='retired' THEN now() ELSE retired_at END,
                    retired_reason=coalesce(:reason,retired_reason),
                    updated_at=now() WHERE id=:id
                """).param("id", id).param("status", status).param("reason",reason).update();
        if (!"active".equals(status)) {
            jdbc.sql("UPDATE iot_simulator_profile SET simulator_status='stopped',next_sample_at=NULL WHERE device_id=:id")
                    .param("id",id).update();
        }
    }

    void lockDevice(long id) {
        jdbc.sql("SELECT id FROM patrol_device WHERE id=:id FOR UPDATE").param("id", id).query(Long.class).optional();
    }

    long retiredCount(List<Long> allowedFields) {
        if (allowedFields != null && allowedFields.isEmpty()) return 0;
        var query = jdbc.sql("SELECT count(*) FROM patrol_device WHERE status='retired'"
                + (allowedFields == null ? "" : " AND field_id IN (:fields)"));
        if (allowedFields != null) query.param("fields", allowedFields);
        return query.query(Long.class).single();
    }

    void reactivate(long id, String status) {
        jdbc.sql("""
                UPDATE patrol_device SET status=:status,online=false,retired_at=NULL,retired_reason=NULL,updated_at=now()
                WHERE id=:id
                """).param("id", id).param("status", status).update();
    }

    void disableCredentials(long id) {
        jdbc.sql("UPDATE iot_device_credential SET enabled=false WHERE device_id=:id AND enabled")
                .param("id",id).update();
    }

    List<Long> simulatorIds(long fieldId) {
        return jdbc.sql("SELECT id FROM patrol_device WHERE field_id=:field AND access_mode='simulated' ORDER BY id")
                .param("field",fieldId).query(Long.class).list();
    }

    List<Long> taskFields(long id) {
        return jdbc.sql("SELECT DISTINCT field_id FROM patrol_task WHERE drone_device_id=:id AND status<>'deleted'")
                .param("id",id).query(Long.class).list();
    }

    List<Long> simulationFields(long id) {
        return jdbc.sql("""
                SELECT field_id FROM patrol_task WHERE drone_device_id=:id
                UNION SELECT field_id FROM patrol_flight WHERE drone_device_id=:id
                """).param("id",id).query(Long.class).list();
    }

    boolean hasRunningFlight(long id) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM patrol_flight p JOIN patrol_task t ON t.id=p.task_id
                JOIN patrol_device d ON d.id=:id
                WHERE (p.drone_device_id=:id OR (p.drone_device_id IS NULL
                    AND (t.drone_device_id=:id OR (t.drone_device_id IS NULL AND t.drone_sn=d.device_sn))))
                    AND p.status IN ('pending','dispatching','flying','processing'))
                """).param("id",id).query(Boolean.class).single();
    }

    boolean hasActiveChildren(long id) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM patrol_device WHERE parent_device_id=:id AND status<>'retired')")
                .param("id",id).query(Boolean.class).single();
    }

    void unbindTasks(long id) {
        jdbc.sql("""
                UPDATE patrol_task SET status='paused',drone_device_id=NULL
                WHERE drone_device_id=:id AND status<>'deleted'
                """).param("id",id).update();
    }

    boolean hasProtectedHistory(long id) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM patrol_flight p JOIN patrol_task t ON t.id=p.task_id
                    JOIN patrol_device d ON d.id=:id
                    WHERE p.drone_device_id=:id OR (p.drone_device_id IS NULL
                        AND (t.drone_device_id=:id OR t.drone_sn=d.device_sn)))
                    OR EXISTS (SELECT 1 FROM patrol_device_maintenance WHERE device_id=:id AND status='completed')
                """).param("id",id).query(Boolean.class).single();
    }

    void clearSimulatedPatrol(long id) {
        jdbc.sql("DELETE FROM patrol_flight WHERE drone_device_id=:id").param("id",id).update();
        jdbc.sql("""
                DELETE FROM patrol_task t WHERE t.drone_device_id=:id
                AND NOT EXISTS (SELECT 1 FROM patrol_flight p WHERE p.task_id=t.id)
                """).param("id",id).update();
        jdbc.sql("UPDATE patrol_task SET status='deleted' WHERE drone_device_id=:id").param("id",id).update();
    }

    void purge(long id) {
        // Completed mission and flight records remain readable after equipment removal.
        jdbc.sql("UPDATE patrol_task SET drone_device_id=NULL WHERE drone_device_id=:id").param("id", id).update();
        jdbc.sql("UPDATE patrol_flight SET drone_device_id=NULL WHERE drone_device_id=:id").param("id", id).update();
        jdbc.sql("DELETE FROM iot_alert_operation WHERE alert_id IN (SELECT id FROM iot_alert WHERE device_id=:id)")
                .param("id", id).update();
        for (String table : List.of("iot_alert", "iot_device_metric_capability", "iot_device_group_member",
                "iot_device_event", "patrol_device_maintenance")) {
            jdbc.sql("DELETE FROM " + table + " WHERE device_id=:id").param("id", id).update();
        }
        jdbc.sql("DELETE FROM patrol_device WHERE id=:id").param("id", id).update();
    }

    boolean hasActiveReferences(long id) {
        return hasRunningFlight(id) || hasActiveChildren(id) || jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM patrol_task WHERE drone_device_id=:id AND status='active')
                """).param("id", id).query(Boolean.class).single();
    }

    boolean conflictsWithChildren(long id, long fieldId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM patrol_device WHERE parent_device_id=:id AND status<>'retired' AND field_id<>:field)
                """).param("id", id).param("field", fieldId).query(Boolean.class).single();
    }

    boolean conflictsWithTasks(long id, long fieldId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM patrol_task WHERE drone_device_id=:id AND status='active' AND field_id<>:field)
                """).param("id", id).param("field", fieldId).query(Boolean.class).single();
    }

    boolean report(long id, String type, Long field, String raw, boolean activeOnly) {
        return jdbc.sql("""
                UPDATE patrol_device d SET last_seen_at=now(),online=true,last_status=data.report,
                  current_phase=coalesce(left(data.report->>'phase',30),current_phase),
                  battery_pct=coalesce(CAST(data.report->>'battery' AS numeric),battery_pct),
                  longitude=coalesce(CAST(data.report->>'lng' AS numeric),longitude),
                  latitude=coalesce(CAST(data.report->>'lat' AS numeric),latitude),
                  altitude_m=coalesce(CAST(data.report->>'altitude' AS numeric),altitude_m),
                  firmware_version=coalesce(left(data.report->>'firmwareVersion',80),firmware_version),
                  fault_code=CASE WHEN jsonb_exists(data.report,'faultCode') THEN left(data.report->>'faultCode',80) ELSE fault_code END,
                  fault_message=CASE WHEN jsonb_exists(data.report,'faultMessage') THEN left(data.report->>'faultMessage',4000) ELSE fault_message END,
                  updated_at=now()
                FROM (SELECT CAST(:report AS jsonb) AS report) data WHERE d.id=:id AND d.device_type=:type
                  AND d.access_mode='real' AND d.status='active' AND (NOT :activeOnly OR d.field_id=CAST(:field AS bigint))
                """)
                .param("id",id).param("type",type).param("report",raw).param("activeOnly",activeOnly)
                .param("field", field).update() == 1;
    }

    List<Long> expire(String type, Instant threshold) {
        return jdbc.sql("""
                UPDATE patrol_device SET online=false,updated_at=now()
                WHERE device_type=:type AND access_mode='real' AND online AND last_seen_at<=:threshold
                RETURNING id
                """).param("type",type).param("threshold",PatrolRepository.timestamp(threshold)).query(Long.class).list();
    }

    List<Long> expireExtended() {
        return jdbc.sql("""
                UPDATE patrol_device d SET online=false,updated_at=now()
                FROM iot_device_type t WHERE t.code=d.device_type AND d.online AND d.last_seen_at IS NOT NULL
                  AND (d.access_mode='simulated' OR d.device_type NOT IN ('drone','dock','sensor'))
                  AND NOT (d.access_mode='simulated' AND d.device_type IN ('sprayer_drone','variable_spreader'))
                  AND d.last_seen_at<=now()-make_interval(secs=>CASE
                    WHEN d.access_mode='simulated' THEN coalesce(d.sample_interval_seconds,60)*3
                    ELSE greatest(coalesce(d.sample_interval_seconds,0)*3,t.default_offline_timeout_seconds) END)
                RETURNING d.id
                """).query(Long.class).list();
    }

    Page<Maintenance> maintenance(long id, Pageable page) {
        var rows = jdbc.sql("""
                SELECT * FROM patrol_device_maintenance WHERE device_id=:id ORDER BY id DESC LIMIT :size OFFSET :offset
                """).param("id",id).param("size",page.getPageSize()).param("offset",page.getOffset())
                .query(this::maintenanceRow).list();
        long total = jdbc.sql("SELECT count(*) FROM patrol_device_maintenance WHERE device_id=:id")
                .param("id",id).query(Long.class).single();
        return new PageImpl<>(rows,page,total);
    }

    Maintenance maintenanceById(long id) {
        return jdbc.sql("SELECT * FROM patrol_device_maintenance WHERE id=:id").param("id",id)
                .query(this::maintenanceRow).optional().orElseThrow(()->new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND,"维护工单不存在"));
    }

    Maintenance saveMaintenance(long id, Long order, MaintenanceInput input, Instant start, Instant completedAt, Instant next) {
        var query=order==null?"""
                INSERT INTO patrol_device_maintenance(device_id,maintenance_type,status,description,operator_name,
                    started_at,completed_at,next_maintenance_at,priority,assigned_to,due_at,resolution)
                VALUES (:id,:type,:status,:description,:operator,:start,:completed,:next,:priority,:assigned,:due,:resolution)
                RETURNING *
                """:"""
                UPDATE patrol_device_maintenance SET maintenance_type=:type,status=:status,description=:description,
                    operator_name=:operator,started_at=:start,completed_at=:completed,next_maintenance_at=:next,
                    priority=:priority,assigned_to=:assigned,due_at=:due,resolution=:resolution,updated_at=now()
                WHERE id=:order AND device_id=:id RETURNING *
                """;
        var statement=jdbc.sql(query).param("id",id).param("type",input.maintenanceType()).param("status",input.status())
                .param("description",input.description().strip()).param("operator",input.operatorName())
                .param("start",PatrolRepository.timestamp(start)).param("completed",PatrolRepository.timestamp(completedAt))
                .param("next",PatrolRepository.timestamp(next)).param("priority",java.util.Objects.requireNonNullElse(input.priority(),"normal"))
                .param("assigned",input.assignedTo()).param("due",PatrolRepository.timestamp(input.dueAt()))
                .param("resolution",input.resolution());
        if (order!=null) statement.param("order",order);
        Maintenance record=statement.query(this::maintenanceRow).single();
        if (completedAt!=null) jdbc.sql("""
                UPDATE patrol_device SET last_maintenance_at=greatest(last_maintenance_at,CAST(:completed AS timestamptz)),
                    next_maintenance_at=coalesce(CAST(:next AS timestamptz),next_maintenance_at),updated_at=now()
                WHERE id=:id AND (last_maintenance_at IS NULL OR last_maintenance_at<=:completed)
                """).param("id",id).param("completed",PatrolRepository.timestamp(completedAt))
                .param("next",PatrolRepository.timestamp(next)).update();
        return record;
    }

    int recordOverdueMaintenance() {
        return jdbc.sql("""
                WITH overdue AS (
                    SELECT id,field_id,next_maintenance_at,ceil(extract(epoch FROM(now()-next_maintenance_at))/86400)::int AS days
                    FROM patrol_device WHERE status='active' AND maintenance_interval_days>0 AND next_maintenance_at<=now()
                    FOR UPDATE SKIP LOCKED
                )
                INSERT INTO iot_device_event(device_id,field_id,event_type,level,summary,payload,actor)
                SELECT id,field_id,'maintenance_due','warning','定检逾期 · 超' || days || '天',
                  jsonb_build_object('cycle',extract(epoch FROM next_maintenance_at)::text,
                                     'nextMaintenanceAt',next_maintenance_at),'系统定检'
                FROM overdue ON CONFLICT DO NOTHING
                """).update();
    }

    boolean setSimulatedFlight(long id, boolean flying, boolean completed) {
        return jdbc.sql("""
                UPDATE patrol_device SET altitude_m=:altitude,current_phase=:phase,updated_at=now()
                WHERE id=:id AND access_mode='simulated' AND device_type='drone'
                  AND (NOT :flying OR coalesce(altitude_m,0)=0)
                """).param("altitude",flying?65.0:0.0)
                .param("phase",flying?"航线巡检中":completed?"返航待命（上次巡航 65m）":"地面待命")
                .param("id",id).param("flying",flying).update()==1;
    }

    private Maintenance maintenanceRow(ResultSet rs, int row) throws SQLException {
        return new Maintenance(rs.getLong("id"),rs.getLong("device_id"),rs.getString("maintenance_type"),
                rs.getString("status"),rs.getString("description"),rs.getString("operator_name"),
                PatrolRepository.time(rs,"started_at"),PatrolRepository.time(rs,"completed_at"),
                PatrolRepository.time(rs,"next_maintenance_at"),PatrolRepository.time(rs,"created_at"),
                rs.getString("priority"),rs.getString("assigned_to"),PatrolRepository.time(rs,"due_at"),
                rs.getString("resolution"),PatrolRepository.time(rs,"updated_at"));
    }

    private PatrolDevice device(ResultSet rs, int row) throws SQLException {
        return new PatrolDevice(rs.getLong("id"),rs.getString("device_type"),rs.getString("device_sn"),
                rs.getString("device_name"),rs.getString("brand"),rs.getString("model"),rs.getObject("field_id",Long.class),
                rs.getString("field_name"),rs.getObject("parent_device_id",Long.class),rs.getString("parent_name"),
                rs.getString("parent_sn"),rs.getObject("parent_online",Boolean.class),rs.getString("status"),
                rs.getBoolean("online"),PatrolRepository.time(rs,"last_seen_at"),rs.getString("current_phase"),
                readJson(rs,"last_status"),number(rs,"battery_pct"),number(rs,"longitude"),
                number(rs,"latitude"),number(rs,"altitude_m"),rs.getString("firmware_version"),
                readJson(rs,"capabilities"),rs.getString("fault_code"),rs.getString("fault_message"),
                PatrolRepository.time(rs,"installed_at"),PatrolRepository.time(rs,"last_maintenance_at"),
                PatrolRepository.time(rs,"next_maintenance_at"),rs.getString("remark"),PatrolRepository.time(rs,"created_at"),
                PatrolRepository.time(rs,"updated_at"),rs.getString("device_type_name"),rs.getString("access_mode"),
                rs.getString("protocol"),rs.getString("install_location"),rs.getObject("sample_interval_seconds",Integer.class),
                number(rs,"signal_strength_pct"),PatrolRepository.time(rs,"last_telemetry_at"),readJson(rs,"metric_codes"),
                readJson(rs,"tags_json"),readJson(rs,"latest_metrics"),PatrolRepository.time(rs,"retired_at"),rs.getString("retired_reason"),rs.getInt("maintenance_interval_days"));
    }

    private static Double number(ResultSet rs, String column) throws SQLException {
        var value = rs.getBigDecimal(column);
        return value == null ? null : value.doubleValue();
    }

    private JsonNode readJson(ResultSet rs, String column) throws SQLException {
        try {
            return json.readTree(rs.getString(column));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SQLException("Invalid device JSON", e);
        }
    }
}
