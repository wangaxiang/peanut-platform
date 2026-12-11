package com.peanut.module.irrigation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class IrrigationTaskCatalog {
    record Task(long id, long fieldId, long deviceId, List<Integer> zoneIds, String triggerType, String mode,
                Integer durationMin, BigDecimal waterAmountM3, BigDecimal actualWaterM3,
                IrrigationProtocol.Fertilizer fertilizer, JsonNode actualFertilizer, Long prescriptionId, Long farmEventId,
                String status, String stagePhase, int progressPct, boolean isSimulated, JsonNode guardrails, String operator,
                String remark, String failureReason, OffsetDateTime scheduledAt, OffsetDateTime startedAt,
                OffsetDateTime finishedAt, OffsetDateTime createdAt) {}
    record Event(long id, long fieldId, Long deviceId, Long taskId, String eventType, String summary,
                 String actor, JsonNode payload, OffsetDateTime createdAt) {}
    static final String CLAIMED = """
            EXISTS (SELECT 1 FROM irrigation_event_log c WHERE c.task_id=t.id AND c.event_type='task_dispatch_claimed')
            """;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    IrrigationTaskCatalog(JdbcClient jdbc,ObjectMapper json) {
        this.jdbc=jdbc;
        this.json=json;
    }

    Task require(long id) {
        return jdbc.sql("SELECT * FROM irrigation_task WHERE id=:id").param("id",id).query(this::read).optional()
                .orElseThrow(() -> IrrigationDeviceService.missing("水肥任务不存在"));
    }

    PageImpl<Task> list(List<Long> fields,Long device,String status,int page,int size) {
        var params=new LinkedHashMap<String,Object>();
        String where=fieldWhere("field_id",fields,params);
        if (device!=null) { where+=" AND device_id=:device"; params.put("device",device); }
        if (status!=null) { where+=" AND status=:status"; params.put("status",status); }
        var pageable=PageRequest.of(page,size);
        long count=jdbc.sql("SELECT count(*) FROM irrigation_task WHERE "+where).params(params).query(Long.class).single();
        var entries=jdbc.sql("SELECT * FROM irrigation_task WHERE " + where + " ORDER BY created_at DESC NULLS LAST,id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size",size).param("offset",pageable.getOffset()).query(this::read).list();
        return new PageImpl<>(entries,pageable,count);
    }

    List<Task> due() {
        return jdbc.sql("SELECT t.* FROM irrigation_task t WHERE t.status='pending' AND t.trigger_type='scheduled' "
                + "AND t.scheduled_at<=now() AND NOT " + CLAIMED + " ORDER BY t.scheduled_at,t.id LIMIT 100").query(this::read).list();
    }

    List<Event> events(List<Long> fields, Long device, int limit) {
        var params = new LinkedHashMap<String, Object>();
        String where = fieldWhere("field_id", fields, params);
        if (device != null) { where += " AND device_id=:device"; params.put("device", device); }
        return jdbc.sql("SELECT id,field_id,device_id,task_id,event_type,summary,actor,payload,created_at FROM irrigation_event_log WHERE "
                + where + " ORDER BY created_at DESC NULLS LAST,id DESC LIMIT :limit")
                .params(params).param("limit", limit)
                .query((row, idx) -> new Event(row.getLong("id"), row.getLong("field_id"),
                        row.getObject("device_id", Long.class), row.getObject("task_id", Long.class),
                        row.getString("event_type"), row.getString("summary"), row.getString("actor"),
                        decode(row.getString("payload"), JsonNode.class), time(row, "created_at")))
                .list();
    }

    boolean dispatched(long id) {
        return jdbc.sql("SELECT " + CLAIMED + " FROM irrigation_task t WHERE id=:id").param("id",id).query(Boolean.class).single();
    }

    static String fieldWhere(String column,List<Long> fields,Map<String,Object> params) {
        if (fields==null) return "TRUE";
        if (fields.isEmpty()) return "FALSE";
        params.put("fields",fields);
        return column+" IN (:fields)";
    }

    private Task read(ResultSet row,int index) throws SQLException {
        java.sql.Array zones=row.getArray("zone_ids");
        try {
            return new Task(row.getLong("id"),row.getLong("field_id"),row.getLong("device_id"),List.of((Integer[])zones.getArray()),
                    row.getString("trigger_type"),row.getString("mode"),row.getObject("duration_min",Integer.class),
                    row.getBigDecimal("water_amount_m3"),row.getBigDecimal("actual_water_m3"),
                    decode(row.getString("fertilizer"),IrrigationProtocol.Fertilizer.class),
                    decode(row.getString("actual_fertilizer"),JsonNode.class),row.getObject("prescription_id",Long.class),
                    row.getObject("farm_event_id",Long.class),row.getString("status"),row.getString("stage_phase"),
                    row.getInt("progress_pct"),row.getBoolean("is_simulated"),decode(row.getString("guardrails"),JsonNode.class),
                    row.getString("operator"),row.getString("remark"),row.getString("failure_reason"),time(row,"scheduled_at"),
                    time(row,"started_at"),time(row,"finished_at"),time(row,"created_at"));
        } finally { zones.free(); }
    }

    private static OffsetDateTime time(ResultSet row,String key) throws SQLException {
        return row.getObject(key,OffsetDateTime.class);
    }
    private <T> T decode(String value,Class<T> type) {
        if (value==null) return null;
        try { return json.readValue(value,type); }
        catch (JsonProcessingException corrupt) { throw new IllegalStateException("Unreadable irrigation task data",corrupt); }
    }
}
