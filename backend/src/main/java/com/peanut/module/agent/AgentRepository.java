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
                    llm_provider AS provider,llm_model AS model,latency_ms AS "latencyMs",created_at AS "createdAt"
                    FROM agent_turn WHERE session_id=:id ORDER BY id) t
                """).param("id",id).query((r,n) -> parse(r.getString(1))).list();
    }
    List<JsonNode> recent(UUID session) {
        return db.sql("""
                SELECT to_jsonb(t)::text FROM (SELECT id,scenario_key AS "scenarioKey",user_message AS message,
                    answer_markdown AS answer FROM agent_turn WHERE session_id=:id ORDER BY id DESC LIMIT 3) t ORDER BY id
                """).param("id",session).query((r,n) -> parse(r.getString(1))).list();
    }
    @Transactional
    public long save(AgriAgentOrchestrator.Chat chat, Session session, Long owner, String scenario,
                     String intent,Object trace,Object whatIf,JsonNode done,int latency) {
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
        return db.sql("""
                INSERT INTO agent_turn(session_id,field_id,scenario_key,user_message,intent,strategy_mode,
                    trace_json,what_if_json,citations_json,answer_markdown,llm_provider,llm_model,latency_ms)
                VALUES (:id,:field,:scenario,:message,:intent,:mode,CAST(:trace AS jsonb),CAST(:whatIf AS jsonb),
                    CAST(:sources AS jsonb),:answer,:provider,:model,:latency) RETURNING id
                """).param("id",session.id()).param("field",session.fieldId()).param("scenario",scenario)
                .param("message",chat.message()).param("intent",intent).param("mode",session.strategyMode().name())
                .param("trace",encode(trace)).param("whatIf",encode(whatIf)).param("sources",done.required("sources").toString())
                .param("answer",done.required("answer").textValue()).param("provider",done.required("provider").textValue())
                .param("model",done.required("model").textValue()).param("latency",latency).query(Long.class).single();
    }
    private JsonNode parse(String value) {
        try { return json.readTree(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
