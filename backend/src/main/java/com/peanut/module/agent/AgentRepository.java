package com.peanut.module.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.auth.AuthService;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
class AgentRepository {
    record Session(UUID id, long fieldId, AgentStrategyMode strategyMode) {}
    static final String ACTION_COLUMNS = """
            id,turn_id AS "turnId",field_id AS "fieldId",scenario_key AS "scenarioKey",
            action_type AS "actionType",safety_level AS "safetyLevel",status,veto_reason AS "vetoReason",
            proposed_payload_json AS "proposedPayload",final_payload_json AS "finalPayload",
            linked_entity_type AS "linkedEntityType",linked_entity_id AS "linkedEntityId",
            operator_name AS "operatorName",decided_at AS "decidedAt",executed_at AS "executedAt",
            created_at AS "createdAt",reflection_json AS receipt
            """;
    private final JdbcClient db;
    private final ObjectMapper json;
    AgentRepository(JdbcClient db,ObjectMapper json) { this.db=db; this.json=json; }

    Session access(UUID id, AuthService.User user) {
        var session = db.sql("""
                SELECT id, field_id, strategy_mode FROM agent_session WHERE id=:id AND field_id IS NOT NULL
                AND created_by IS NOT DISTINCT FROM CAST(:owner AS bigint)
                """).param("id",id).param("owner",owner(user)).query((r,n) -> new Session(id,r.getLong(2),
                        AgentStrategyMode.valueOf(r.getString(3)))).optional().orElseThrow(AgentRepository::missing);
        if (user != null) user.checkField(session.fieldId());
        // 已生成的摘要也会提及其他地块，权限收缩后不能只过滤地图标记。
        if (user!=null && user.scoped()) {
            db.sql("""
                    SELECT DISTINCT (item->>'fieldId')::bigint FROM agent_turn t
                    CROSS JOIN LATERAL jsonb_array_elements(t.fleet_plan_json->'items') item
                    WHERE session_id=:id AND fleet_plan_json IS NOT NULL
                    """).param("id",id).query(Long.class).list().forEach(user::checkField);
        }
        return session;
    }
    static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND,"会话不存在"); }
    static Long owner(AuthService.User user) { return user == null ? null : user.id(); }
    List<JsonNode> sessions(long field, AuthService.User user) {
        if (user != null) user.checkField(field);
        return db.sql("""
                SELECT to_jsonb(s)::text FROM (SELECT id,field_id AS "fieldId",strategy_mode AS "strategyMode",
                    title,created_at AS "createdAt",updated_at AS "updatedAt" FROM agent_session
                    WHERE field_id=:field AND created_by IS NOT DISTINCT FROM CAST(:owner AS bigint)
                    ORDER BY updated_at DESC,id DESC) s
                """).param("field",field).param("owner",owner(user)).query((r,n) -> parse(r.getString(1))).list();
    }
    List<JsonNode> turns(UUID id, AuthService.User user) {
        access(id,user);
        return db.sql("""
                SELECT to_jsonb(t)::text FROM (SELECT id,session_id AS "sessionId",field_id AS "fieldId",
                    scenario_key AS "scenarioKey",user_message AS "userMessage",intent,strategy_mode AS "strategyMode",
                    trace_json AS trace,what_if_json AS "whatIf",citations_json AS sources,answer_markdown AS answer,
                    llm_provider AS provider,llm_model AS model,latency_ms AS "latencyMs",created_at AS "createdAt",
                    spatial_directive_json AS "spatialDirective",fleet_plan_json AS "fleetPlan",
                    (SELECT coalesce(jsonb_agg(a ORDER BY a.id),'[]'::jsonb)
                     FROM (SELECT %s FROM agent_action_audit WHERE turn_id=turns.id) a) AS actions
                    FROM agent_turn turns WHERE session_id=:id ORDER BY id) t
                """.formatted(ACTION_COLUMNS)).param("id",id).query((r,n) -> parse(r.getString(1))).list();
    }
    List<JsonNode> recent(UUID session) {
        return db.sql("""
                SELECT to_jsonb(t)::text FROM (SELECT id,scenario_key AS "scenarioKey",user_message AS message,
                    answer_markdown AS answer FROM agent_turn WHERE session_id=:id ORDER BY id DESC LIMIT 3) t ORDER BY id
                """).param("id",session).query((r,n) -> parse(r.getString(1))).list();
    }
    @Transactional
    public long save(AgriAgentOrchestrator.Chat chat, Session session, Long owner, String scenario,
                     String intent,Object trace,Object whatIf,JsonNode done,int latency,
                     List<AgentProposals.Card> cards,AgentProposals.Spatial spatial) {
        if (chat.sessionId() == null) {
            db.sql("""
                    INSERT INTO agent_session(id,field_id,strategy_mode,title,created_by)
                    VALUES (:id,:field,:mode,left(:message,160),:owner)
                    """).param("id",session.id()).param("field",session.fieldId()).param("mode",session.strategyMode().name())
                    .param("message",chat.message()).param("owner",owner).update();
        } else {
            int count = db.sql("""
                    UPDATE agent_session SET updated_at=now(),strategy_mode=:mode WHERE id=:id AND field_id=:field
                    AND created_by IS NOT DISTINCT FROM CAST(:owner AS bigint)
                    """).param("id",session.id()).param("field",session.fieldId()).param("owner",owner)
                    .param("mode",session.strategyMode().name()).update();
            if (count != 1) throw missing();
        }
        long turn=db.sql("""
                INSERT INTO agent_turn(session_id,field_id,scenario_key,user_message,intent,strategy_mode,
                    trace_json,what_if_json,citations_json,answer_markdown,llm_provider,llm_model,latency_ms,spatial_directive_json,fleet_plan_json)
                VALUES (:id,:field,:scenario,:message,:intent,:mode,CAST(:trace AS jsonb),CAST(:whatIf AS jsonb),
                    CAST(:sources AS jsonb),:answer,:provider,:model,:latency,CAST(:spatial AS jsonb),CAST(:fleet AS jsonb)) RETURNING id
                """).param("id",session.id()).param("field",session.fieldId()).param("scenario",scenario)
                .param("message",chat.message()).param("intent",intent).param("mode",session.strategyMode().name())
                .param("trace",encode(trace)).param("whatIf",whatIf==null?null:encode(whatIf)).param("sources",done.required("sources").toString())
                .param("answer",done.required("answer").textValue()).param("provider",done.required("provider").textValue())
                .param("model",done.required("model").textValue()).param("latency",latency)
                .param("fleet",done.has("fleetPlan")?done.get("fleetPlan").toString():null)
                .param("spatial",encode(spatial)).query(Long.class).single();
        var recommended=tree(whatIf).at("/whatIf/recommended");
        var saved=recommended.path("savedYuanPerMu");
        for (var card:cards) {
            insertAction(turn,scenario,card);
            // 同一方案的配套处方和主任务共享止损预测，仅归给主动作。
            boolean matches=switch (recommended.path("action").asText()) {
                case "IRRIGATION_AND_CALCIUM" -> "IRRIGATION_TASK".equals(card.actionType());
                case "SPRAY_AND_GROWTH_CONTROL" -> "PRESCRIPTION_DRAFT".equals(card.actionType())
                        && "spray".equals(card.proposedPayload().path("mapType").asText());
                default -> false;
            };
            if (matches && card.fieldId()==session.fieldId() && card.status().equals("PENDING") && saved.isNumber()) {
                db.sql("UPDATE agent_action_audit SET expected_gain_yuan_per_mu=:gain WHERE id=:id")
                        .param("gain",saved.decimalValue()).param("id",card.id()).update();
                saved=com.fasterxml.jackson.databind.node.NullNode.instance;
            }
        }
        return turn;
    }

    void insertAction(Long turn,String scenario,AgentProposals.Card card) {
        db.sql("""
                INSERT INTO agent_action_audit(id,turn_id,field_id,scenario_key,action_type,safety_level,status,
                        veto_reason,proposed_payload_json)
                VALUES (:id,:turn,:field,:scenario,:type,:level,:status,:reason,CAST(:payload AS jsonb))
                """).param("id",card.id()).param("turn",turn).param("field",card.fieldId()).param("scenario",scenario)
                .param("type",card.actionType()).param("level",card.safetyLevel()).param("status",card.status())
                .param("reason",card.vetoReason()).param("payload",card.proposedPayload().toString()).update();
    }
    JsonNode tree(Object value) { return json.valueToTree(value); }
    JsonNode parse(String value) {
        try { return json.readTree(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
