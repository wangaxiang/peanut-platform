package com.peanut.module.irrigation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class IrrigationWaterLedger {
    public record Totals(long irrigationExecutedCount, BigDecimal totalWaterM3,long rainSkipCount,BigDecimal rainSkipSavedWaterM3) {
        public static Totals empty() { return new Totals(0,BigDecimal.ZERO,0,BigDecimal.ZERO); }
    }
    public record Entries(Totals totals,List<ObjectNode> timeline) {}
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    IrrigationWaterLedger(JdbcClient jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }

    public Totals totals(List<Long> fields,OffsetDateTime cutoff) {
        var p=new LinkedHashMap<String,Object>();
        var scope=IrrigationTaskCatalog.fieldWhere("field_id",fields,p);
        return jdbc.sql("""
                SELECT a.count,a.water,b.count,b.water FROM
                  (SELECT count(*) AS count,coalesce(sum(actual_water_m3),0) AS water FROM irrigation_task
                    WHERE status='done' AND coalesce(finished_at,created_at)>=:cutoff AND
                """+scope+"""
                  ) a CROSS JOIN
                  (SELECT count(*) AS count,coalesce(sum(CASE WHEN jsonb_typeof(payload->'savedWaterM3')='number'
                         THEN (payload->>'savedWaterM3')::numeric ELSE 0 END),0) AS water
                    FROM irrigation_event_log WHERE event_type='rain_skip' AND created_at>=:cutoff AND
                """+scope+") b").params(p).param("cutoff",cutoff)
                .query((r,n)->new Totals(r.getLong(1),r.getBigDecimal(2),r.getLong(3),r.getBigDecimal(4))).single();
    }

    public Entries read(List<Long> fields,OffsetDateTime cutoff) {
        var p=new LinkedHashMap<String,Object>();
        var scope=IrrigationTaskCatalog.fieldWhere("t.field_id",fields,p);
        var rows=jdbc.sql("""
                SELECT jsonb_build_object('id', t.id,'fieldId',t.field_id,'fieldName',f.name,
                    'title', CASE WHEN t.mode='fertigation' THEN '水肥同施' ELSE '纯水灌溉' END,
                    'mapType','irrigation','operationType','irrigation','status','executed','taskStatus',t.status,
                    'mode',t.mode,'actualWaterM3',t.actual_water_m3,'stagePhase',t.stage_phase,
                    'executedAt',coalesce(t.finished_at,t.created_at),'executionProgress',t.progress_pct,
                    'isSimulated',t.is_simulated,'prescriptionId',t.prescription_id,'farmEventId',t.farm_event_id,
                    'actualSummary',jsonb_build_object('actualWaterM3',t.actual_water_m3,'simulated',t.is_simulated),
                    'farmEvent',CASE WHEN e.id IS NOT NULL THEN jsonb_build_object('id',e.id,'eventType',e.event_type,
                           'eventDate',e.event_date,'amount',e.amount,'unit',e.unit,'remark',e.remark,'operator',e.operator) END)::text
                FROM irrigation_task t JOIN field f ON t.field_id=f.id LEFT JOIN farm_event e ON e.id=t.farm_event_id AND e.field_id=t.field_id
                WHERE t.status='done' AND coalesce(t.finished_at,t.created_at)>=:cutoff AND
                """+scope).params(p).param("cutoff",cutoff).query((r,n)->{
                    try { return (ObjectNode)json.readTree(r.getString(1)); }
                    catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
                }).list();
        return new Entries(totals(fields,cutoff),rows);
    }
}
