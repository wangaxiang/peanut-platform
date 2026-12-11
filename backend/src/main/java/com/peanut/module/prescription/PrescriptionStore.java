package com.peanut.module.prescription;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

@Repository
class PrescriptionStore {
    private static final String LIGHT = """
            p.id,p.field_id,p.flight_id,p.map_type,p.title,p.growth_stage,p.source_mode,p.grid_size_m,
            p.applicator_mode,p.target_pest_code,p.chemical_name,p.water_volume_l_per_mu,p.status,p.summary,
            p.device_id,p.execution_mode,p.execution_progress,p.confirmed_at,p.confirmed_by,
            p.executed_at,p.farm_event_id,p.failure_reason,p.created_at,p.updated_at
            """;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    PrescriptionStore(JdbcClient jdbc,ObjectMapper json) {
        this.jdbc=jdbc;
        this.json=json;
    }

    ObjectNode require(long id,boolean lock) {
        return jdbc.sql("SELECT to_jsonb(p)::text FROM prescription_map p WHERE p.id=:id"+(lock?" FOR UPDATE":""))
                .param("id",id).query((rs,n)->object(rs.getString(1))).optional()
                .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"处方不存在"));
    }

    ObjectNode latest(long field) {
        return jdbc.sql("""
                SELECT (to_jsonb(p)-'original_zones')::text FROM prescription_map p
                WHERE field_id=:field AND status IN ('draft','confirmed','executing','executed')
                ORDER BY created_at DESC NULLS LAST,id DESC LIMIT 1
                """).param("field",field).query((rs,n)->camel(object(rs.getString(1)))).optional().orElse(null);
    }

    record Page(List<ObjectNode> content,long totalElements,int page,int size,long totalPages) {}

    Page list(List<Long> fields,String type,String status,int page,int size) {
        if (fields!=null && fields.isEmpty()) return new Page(List.of(),0,page,size,0);
        var params=new HashMap<String,Object>();
        String where=scope(fields,type,params);
        if (status!=null && !status.isBlank()) {
            where+=" AND p.status=:status";
            params.put("status",status);
        }
        long total=jdbc.sql("SELECT count(*) FROM prescription_map p WHERE "+where)
                .params(params).query(Long.class).single();
        var content=jdbc.sql("SELECT row_to_json(r)::text FROM (SELECT "+LIGHT+"""
                FROM prescription_map p WHERE
                """+where+" ORDER BY p.created_at DESC NULLS LAST,p.id DESC LIMIT :size OFFSET :offset) r")
                .params(params).param("size",size).param("offset",(long)page*size)
                .query((rs,n)->camel(object(rs.getString(1)))).list();
        return new Page(content,total,page,size,(total+size-1)/size);
    }

    static String scope(List<Long> fields,String type,Map<String,Object> params) {
        String where=fields==null ? "TRUE" : fields.isEmpty() ? "FALSE" : "p.field_id IN (:fields)";
        if (fields!=null && !fields.isEmpty()) params.put("fields",fields);
        if (type!=null && !type.isBlank()) {
            if (!List.of("fertilize","spray").contains(type)) throw PrescriptionAccess.bad("mapType 无效");
            where+=" AND p.map_type=:type";
            params.put("type",type);
        }
        return where;
    }

    long insert(ObjectNode row) {
        return jdbc.sql("""
                INSERT INTO prescription_map(field_id,flight_id,map_type,title,growth_stage,source_mode,grid_size_m,
                    applicator_mode,target_pest_code,chemical_name,water_volume_l_per_mu,zones,original_zones,
                    summary,guardrails,status)
                SELECT field_id,flight_id,map_type,title,growth_stage,source_mode,grid_size_m,applicator_mode,
                    target_pest_code,chemical_name,water_volume_l_per_mu,zones,original_zones,summary,guardrails,'draft'
                FROM jsonb_populate_record(NULL::prescription_map,CAST(:row AS jsonb))
                RETURNING id
                """).param("row",row.toString()).query(Long.class).single();
    }

    void edit(long id,ObjectNode row) {
        jdbc.sql("""
                UPDATE prescription_map p SET zones=r.zones,title=r.title,chemical_name=r.chemical_name,
                    applicator_mode=r.applicator_mode,water_volume_l_per_mu=r.water_volume_l_per_mu,
                    summary=r.summary,guardrails=r.guardrails,updated_at=now()
                FROM jsonb_populate_record(NULL::prescription_map,CAST(:row AS jsonb)) r WHERE p.id=:id
                """).param("row",row.toString()).param("id",id).update();
    }

    void log(long id,String event,String from,String to,String actor,JsonNode payload) {
        jdbc.sql("""
                INSERT INTO prescription_execution_log(prescription_id,event_type,status_from,status_to,actor,payload)
                VALUES(:id,:event,:from,:to,:actor,CAST(:payload AS jsonb))
                """).param("id",id).param("event",event).param("from",from).param("to",to).param("actor",actor)
                .param("payload",payload.toString()).update();
    }

    ObjectNode detail(ObjectNode row) {
        var result=camel(row);
        long id=row.path("id").longValue();
        result.set("executionLogs",json.valueToTree(jdbc.sql("""
                SELECT to_jsonb(l)::text FROM prescription_execution_log l WHERE l.prescription_id=:id
                ORDER BY created_at,id
                """).param("id",id).query((rs,n)->camel(object(rs.getString(1)))).list()));
        var device=device(row.path("device_id").isNumber()?row.path("device_id").longValue():null,false);
        if (device!=null && device.path("field_id").longValue()!=row.path("field_id").longValue()) device=null;
        result.set("device",device==null?null:camel(device));
        return result;
    }

    ObjectNode device(Long id,boolean lock) {
        if (id==null) return null;
        return jdbc.sql("""
                SELECT jsonb_build_object('id',d.id,'field_id',d.field_id,'device_sn',d.device_sn,
                       'device_name',d.device_name,'device_type',d.device_type,'online',d.online,'status',d.status,
                       'access_mode',d.access_mode,'capabilities',t.capability_schema||d.capabilities)::text
                FROM patrol_device d JOIN iot_device_type t ON t.code=d.device_type WHERE d.id=:id
                """+(lock?" FOR UPDATE OF d":"")).param("id",id)
                .query((rs,n)->object(rs.getString(1))).optional().orElse(null);
    }

    ObjectNode object(String raw) {
        try {
            return (ObjectNode)json.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid stored prescription JSON",e);
        }
    }

    ObjectNode camel(ObjectNode row) {
        var result=json.createObjectNode();
        row.fields().forEachRemaining(entry->{
            var parts=entry.getKey().split("_");
            var name=new StringBuilder(parts[0]);
            for (int i=1;i<parts.length;i++) name.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
            result.set(name.toString(),entry.getValue());
        });
        return result;
    }
}
