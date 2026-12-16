package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.field.*;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class FieldMemoryService {
    private final JdbcClient db;
    private final AgentRepository repo;
    private final FieldOverview overview;
    private final PeanutYieldService yields;
    private final DemoScenarioService scenes;

    FieldMemoryService(JdbcClient db,AgentRepository repo,FieldOverview overview,PeanutYieldService yields,DemoScenarioService scenes) {
        this.db=db; this.repo=repo; this.overview=overview; this.yields=yields; this.scenes=scenes;
    }

    List<JsonNode> list(long field,HttpServletRequest request) {
        AuthHttp.requireField(request,field,false);
        return db.sql("""
                SELECT to_jsonb(m) FROM (SELECT id,field_id AS "fieldId",memory_type AS "memoryType",title,content,
                    structured_json AS "structuredJson",source,active,expires_at AS "expiresAt",created_at AS "createdAt",
                    updated_at AS "updatedAt",expires_at IS NOT NULL AND expires_at<=now() AS expired,
                    CASE WHEN expires_at IS NOT NULL THEN greatest(0,ceil(extract(epoch FROM expires_at-now())/86400)) END AS "remainingDays"
                FROM agent_field_memory WHERE field_id=:f ORDER BY updated_at DESC,id DESC) m
                """).param("f",field).query((r,n)->repo.parse(r.getString(1))).list();
    }

    private String required(JsonNode body,String key) {
        if (!body.path(key).isTextual() || body.get(key).asText().isBlank())
            throw new ResponseStatusException(BAD_REQUEST,"请填写记忆类型、标题和内容");
        return body.get(key).asText().strip();
    }

    long create(long field,JsonNode body,HttpServletRequest request) {
        AuthHttp.requireField(request,field,true);
        String type=required(body,"memoryType"), title=required(body,"title"), content=required(body,"content");
        if (!Set.of("PREFERENCE","AGRONOMY_NOTE","HARDWARE_NOTE","PESTICIDE_INTERVAL").contains(type) || title.length()>120)
            throw new ResponseStatusException(BAD_REQUEST,"请核对记忆类型与标题长度");
        OffsetDateTime expires=null;
        if (body.hasNonNull("expiresAt")) {
            try { expires=OffsetDateTime.parse(body.get("expiresAt").asText()); }
            catch (java.time.format.DateTimeParseException error) { throw new ResponseStatusException(BAD_REQUEST,"请提供带时区的到期时间"); }
        }
        return db.sql("""
                INSERT INTO agent_field_memory(field_id,memory_type,title,content,source,expires_at)
                SELECT id,:type,:title,:content,'EXPLICIT',:expires FROM field WHERE id=:f RETURNING id
                """).param("f",field).param("type",type).param("title",title).param("content",content)
                .param("expires",expires).query(Long.class).optional().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"地块不存在"));
    }

    void patch(long field,long id,JsonNode body,HttpServletRequest request) {
        AuthHttp.requireField(request,field,true);
        if ((!body.has("active") && !body.has("content")) || body.has("active") && !body.get("active").isBoolean())
            throw new ResponseStatusException(BAD_REQUEST,"请提供有效的启停状态或记忆内容");
        check(db.sql("""
                UPDATE agent_field_memory SET active=coalesce(:active,active),content=coalesce(:content,content),updated_at=now()
                WHERE id=:id AND field_id=:f
                """).param("id",id).param("f",field).param("active",body.has("active")?body.get("active").booleanValue():null)
                .param("content",body.has("content")?required(body,"content"):null).update());
    }

    void delete(long field,long id,HttpServletRequest request) {
        AuthHttp.requireField(request,field,true);
        check(db.sql("DELETE FROM agent_field_memory WHERE id=:id AND field_id=:f").param("id",id).param("f",field).update());
    }

    private void check(int count) {
        if (count!=1) throw new ResponseStatusException(NOT_FOUND,"地块记忆不存在");
    }

    List<String> active(long field) {
        return db.sql("""
                SELECT CASE WHEN title=content THEN content ELSE title||'：'||content END||CASE WHEN memory_type='PESTICIDE_INTERVAL'
                    THEN '，复核安全间隔与药剂轮换' ELSE '' END
                FROM agent_field_memory WHERE field_id=:f AND active AND (expires_at IS NULL OR expires_at>now())
                ORDER BY (memory_type='PESTICIDE_INTERVAL') DESC,(memory_type='OUTCOME_REVIEW'),updated_at DESC,id DESC
                """).param("f",field).query(String.class).list();
    }

    Optional<BigDecimal> scale(long field) {
        return db.sql("""
                SELECT (structured_json->>'waterScaleFactor')::numeric FROM agent_field_memory
                WHERE field_id=:f AND memory_type='PREFERENCE' AND active AND (expires_at IS NULL OR expires_at>now())
                  AND structured_json->>'actionType'='IRRIGATION_TASK' AND structured_json->>'waterScaleFactor' IS NOT NULL
                ORDER BY updated_at DESC,id DESC LIMIT 1
                """).param("f",field).query(BigDecimal.class).optional();
    }

    @Transactional(propagation=Propagation.REQUIRES_NEW)
    void learnFromEdit(long field) {
        db.sql("SELECT id FROM field WHERE id=:f FOR UPDATE").param("f",field).query(Long.class).single();
        var ratios=db.sql("""
                SELECT (final_payload_json->>'waterM3PerMu')::numeric / nullif((proposed_payload_json->>'waterM3PerMu')::numeric,0)
                FROM agent_action_audit WHERE field_id=:f AND status='EXECUTED' AND action_type='IRRIGATION_TASK'
                ORDER BY executed_at DESC,id DESC LIMIT 3
                """).param("f",field).query(BigDecimal.class).list();
        var sum=BigDecimal.ZERO;
        int direction=0,count=0;
        for (var ratio:ratios) {
            if (ratio==null || ratio.signum()<=0) break;
            int sign=ratio.compareTo(new BigDecimal("0.90"))<=0?-1:ratio.compareTo(new BigDecimal("1.10"))>=0?1:0;
            if (sign==0 || direction!=0 && direction!=sign) break;
            direction=sign;
            sum=sum.add(ratio);
            count++;
        }
        if (count<2) return;
        var factor=sum.divide(BigDecimal.valueOf(count),4,java.math.RoundingMode.HALF_UP)
                .max(new BigDecimal("0.60")).min(new BigDecimal("1.30"));
        String title="灌溉偏好 · "+(direction<0?"减量":"增量")+"约 "+Math.round(Math.abs(factor.doubleValue()-1)*100)+"%";
        var data=repo.tree(Map.of("actionType","IRRIGATION_TASK","waterScaleFactor",factor,"sampleCount",count));
        String content="最近连续 "+count+" 次同向调整灌水定额，按推荐量的 "+factor.stripTrailingZeros().toPlainString()+" 倍预填";
        db.sql("""
                WITH changed AS (
                    UPDATE agent_field_memory SET title=:title,content=:content,structured_json=CAST(:data AS jsonb),updated_at=now()
                    WHERE field_id=:f AND source='LEARNED_FROM_EDIT' AND memory_type='PREFERENCE'
                        AND structured_json->>'actionType'='IRRIGATION_TASK' RETURNING id
                )
                INSERT INTO agent_field_memory(field_id,memory_type,title,content,structured_json,source)
                SELECT :f,'PREFERENCE',:title,:content,CAST(:data AS jsonb),'LEARNED_FROM_EDIT' WHERE NOT EXISTS (SELECT 1 FROM changed)
                """).param("f",field).param("title",title).param("content",content).param("data",data.toString()).update();
    }

    @Transactional
    public List<JsonNode> review(long field,HttpServletRequest request) {
        AuthHttp.requireField(request,field,true);
        return review(field,false);
    }

    @Transactional
    public List<JsonNode> reviewInternal(long field) {
        return scenes.active()?List.of():review(field,true);
    }

    private List<JsonNode> review(long field,boolean automatic) {
        return scenes.with(scenes.snapshot(),()->{
            var scene=scenes.status();
            var health=yields.evaluate(field).healthScore();
            var soil=overview.metrics(List.of(field)).stream().findFirst().orElse(null);
            var results=new ArrayList<JsonNode>();
            var rows=db.sql("""
                    SELECT id,executed_at,expected_gain_yuan_per_mu,reflection_json->>'reflectionSummary' AS previous_summary
                    FROM agent_action_audit a WHERE field_id=:f AND scenario_key=:scene AND status='EXECUTED' AND executed_at IS NOT NULL
                      AND (NOT :automatic OR action_type<>'IRRIGATION_TASK' OR
                        (executed_at<=now()-interval '24 hours' AND EXISTS
                          (SELECT 1 FROM irrigation_task t WHERE t.id=a.linked_entity_id AND t.status='done' AND NOT t.is_simulated)))
                      AND action_type IN ('IRRIGATION_TASK','FARM_EVENT_BATCH','PRESCRIPTION_DRAFT')
                      AND reflection_json->>'outcomeReviewed' IS DISTINCT FROM 'true'
                    ORDER BY executed_at DESC,id DESC LIMIT 30 FOR UPDATE
                    """).param("f",field).param("scene",scene.code()).param("automatic",automatic).query().listOfRows();
            for (var row:rows) {
                long id=((Number)row.get("id")).longValue();
                var executed=((java.sql.Timestamp)row.get("executed_at")).toInstant();
                boolean fresh=soil!=null && !scene.active() && "real".equals(soil.moistureSource()) && soil.relativeFcPct()!=null && soil.moistureAt()!=null
                        && !soil.moistureStale() && soil.moistureAt().toInstant().isAfter(executed);
                if (automatic && !fresh && row.get("previous_summary")!=null) continue;
                var gain=row.get("expected_gain_yuan_per_mu");
                String summary=(gain==null?"":"预期止损 "+gain+" 元/亩。")+(fresh?
                        "执行后实测墒情 "+soil.relativeFcPct()+"% FC，当前健康分 "+health+"，尚不能据此确认实际收益。":
                        "已执行，待新一轮田间监测回传后更新量化后效");
                ObjectNode data=repo.tree(Map.of("actionId",id,"outcomeReviewed",fresh,"reflectionSummary",summary,
                        "healthScore",health,"scenarioKey",scene.code())).deepCopy();
                if (soil!=null && soil.relativeFcPct()!=null) data.put("moistureFc",soil.relativeFcPct()).put("moistureSource",soil.moistureSource());
                db.sql("""
                        UPDATE agent_action_audit SET reflection_json=coalesce(reflection_json,'{}'::jsonb)||CAST(:data AS jsonb)
                        WHERE id=:id
                        """).param("data",data.toString()).param("id",id).update();
                db.sql("""
                        WITH changed AS (
                            UPDATE agent_field_memory SET content=:text,structured_json=CAST(:data AS jsonb),updated_at=now()
                            WHERE field_id=:f AND memory_type='OUTCOME_REVIEW' AND structured_json->>'actionId'=:id RETURNING id
                        )
                        INSERT INTO agent_field_memory(field_id,memory_type,title,content,source,structured_json)
                        SELECT :f,'OUTCOME_REVIEW',:title,:text,'REFLECTION',CAST(:data AS jsonb) WHERE NOT EXISTS (SELECT 1 FROM changed)
                        """).param("f",field).param("text",summary).param("title","作业复盘 #"+id+" · "+scene.name())
                        .param("id",Long.toString(id)).param("data",data.toString()).update();
                results.add(data);
            }
            return results;
        });
    }
}
