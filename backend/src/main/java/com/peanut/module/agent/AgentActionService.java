package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthHttp;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@Service
public class AgentActionService {
    private static final String SELECT="SELECT to_jsonb(a)::text FROM (SELECT "+AgentRepository.ACTION_COLUMNS+
            " FROM agent_action_audit WHERE ";
    private final JdbcClient db;
    private final ObjectMapper json;
    private final AgentRepository repo;
    private final AgentExecution execution;
    private final TransactionTemplate transactions;

    private final FieldMemoryService memories;
    AgentActionService(JdbcClient db,ObjectMapper json,AgentRepository repo,AgentExecution execution,TransactionTemplate transactions,FieldMemoryService memories) {
        this.memories=memories;
        this.db=db; this.json=json; this.repo=repo; this.execution=execution; this.transactions=transactions;
    }

    public List<JsonNode> list(long fieldId,HttpServletRequest request) {
        AuthHttp.requireField(request,fieldId,false);
        return db.sql(SELECT+"field_id=:field ORDER BY id DESC LIMIT 100) a").param("field",fieldId)
                .query((r,n)->repo.parse(r.getString(1))).list();
    }

    private ObjectNode read(long id) {
        return db.sql(SELECT+"id=:id AND field_id IS NOT NULL) a").param("id",id)
                .query((r,n)->(ObjectNode)repo.parse(r.getString(1))).optional()
                .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"审批记录不存在"));
    }

    private ObjectNode pending(long id,HttpServletRequest request) {
        var user=AuthHttp.user(request);
        if (user!=null && !"OPERATOR".equals(user.role()) && !"ADMIN".equals(user.role()))
            throw new ResponseStatusException(FORBIDDEN,"当前账户无权审批或驳回");
        var row=read(id);
        AuthHttp.requireField(request,row.required("fieldId").longValue(),true);
        if ("VETOED_BLOCKED".equals(row.path("status").textValue()) || "VETOED_BLOCKED".equals(row.path("actionType").textValue()))
            throw new ResponseStatusException(BAD_REQUEST,"已触发农学红线，禁止派发："+row.path("vetoReason").asText());
        if (!"PENDING".equals(row.path("status").textValue())) throw decided();
        return row;
    }

    private static ResponseStatusException decided() {
        return new ResponseStatusException(CONFLICT,"该动作已处理，请刷新审批记录");
    }

    private static String actor(HttpServletRequest request) {
        var user=AuthHttp.user(request);
        return user==null ? "local-admin" : user.username();
    }

    public JsonNode reject(long id,String reason,HttpServletRequest request) {
        var action=pending(id,request);
        int changed=db.sql("""
                UPDATE agent_action_audit SET status='REJECTED',veto_reason=:reason,decided_at=now(),operator_name=:actor
                WHERE id=:id AND field_id=:field AND status='PENDING'
                """).param("reason",reason).param("actor",actor(request)).param("id",id)
                .param("field",action.required("fieldId").longValue()).update();
        if (changed!=1) throw decided();
        return read(id);
    }

    public JsonNode approve(long id,JsonNode finalPayload,HttpServletRequest request) {
        var action=pending(id,request);
        long field=action.required("fieldId").longValue();
        var proposed=action.required("proposedPayload");
        var payload=finalPayload==null || finalPayload.isNull() ? proposed : finalPayload;
        if (!payload.isObject() || !payload.path("fieldId").isIntegralNumber() || !payload.path("fieldId").canConvertToLong()
                || payload.path("fieldId").longValue()!=field)
            throw new ResponseStatusException(BAD_REQUEST,"审批参数必须属于原地块");
        String decision=decision(proposed,payload);
        var receipt=json.createObjectNode().put("decision",decision);
        String actor=actor(request);
        // Claim once before any external dispatch. Concurrent approve/reject requests cannot both win.
        int changed=db.sql("""
                UPDATE agent_action_audit SET status=:status,final_payload_json=CAST(:payload AS jsonb),
                    operator_name=:actor,decided_at=now(),reflection_json=CAST(:receipt AS jsonb)
                WHERE id=:id AND field_id=:field AND status='PENDING'
                """).param("status",decision).param("payload",payload.toString()).param("actor",actor)
                .param("receipt",receipt.toString()).param("id",id).param("field",field).update();
        if (changed!=1) throw decided();
        try {
            transactions.executeWithoutResult(tx->{
                var link=execution.execute(action,payload,actor,request);
                receipt.put("deepLink",link.deepLink()).put("memoryHint",link.memoryHint());
                receipt.set("entityIds",json.valueToTree(link.ids()));
                db.sql("""
                        UPDATE agent_action_audit SET status='EXECUTED',executed_at=now(),linked_entity_type=:type,
                            linked_entity_id=:linked,reflection_json=CAST(:receipt AS jsonb) WHERE id=:id
                        """).param("type",link.type()).param("linked",link.ids().getFirst()).param("id",id)
                        .param("receipt",receipt.toString()).update();
                if ("MODIFIED_APPROVED".equals(decision) && "IRRIGATION_TASK".equals(action.path("actionType").asText()))
                    memories.learnFromEdit(field);
            });
        } catch (RuntimeException failure) {
            String reason=failure instanceof ResponseStatusException e && e.getReason()!=null ? e.getReason()
                    : "执行失败，请核对动作参数、设备状态及业务服务";
            org.slf4j.LoggerFactory.getLogger(AgentActionService.class).warn("审批动作 {} 执行失败",id,failure);
            db.sql("""
                    UPDATE agent_action_audit SET status='FAILED',reflection_json=CAST(:receipt AS jsonb)
                    WHERE id=:id AND status=:decision
                    """).param("id",id).param("decision",decision)
                    .param("receipt",json.createObjectNode().put("decision",decision).put("errorMessage",reason).toString()).update();
        }
        var result=read(id);
        result.setAll((ObjectNode)result.required("receipt"));
        return result;
    }

    static String decision(JsonNode proposed,JsonNode payload) {
        ObjectNode before=proposed.deepCopy(), after=payload.deepCopy();
        before.remove("acknowledgeWarnings");
        after.remove("acknowledgeWarnings");
        boolean same=before.equals((a,b)->a.isNumber() && b.isNumber()
                ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b)?0:1,after);
        return same?"APPROVED":"MODIFIED_APPROVED";
    }
}
