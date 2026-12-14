package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.field.*;
import com.peanut.module.knowledge.KnowledgeModelClient;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class WatchdogService {
    private static final String RULES="""
            SELECT id,field_id,condition_json || action_template_json || jsonb_build_object(
                'id',id,'fieldId',field_id,'naturalText',natural_text,'name',name,'enabled',enabled,
                'cooldownHours',cooldown_hours,'lastTriggeredAt',last_triggered_at) AS rule FROM agent_watchdog_rule
            """;
    private static final String EVENTS="""
            SELECT jsonb_build_object('id',e.id,'fieldId',e.field_id,'ruleId',e.rule_id,'scenarioKey',e.scenario_key,
                'snapshot',e.snapshot_json,'triggeredAt',e.triggered_at,'actionAuditId',e.action_audit_id,
                'acknowledged',e.acknowledged,'action',(SELECT to_jsonb(a) FROM (SELECT %s
                  FROM agent_action_audit WHERE id=e.action_audit_id AND field_id=e.field_id) a))
            FROM agent_watchdog_event e
            """.formatted(AgentRepository.ACTION_COLUMNS);
    private final JdbcClient db;
    private final TransactionTemplate transactions;
    private final AgentRepository repo;
    private final AgentProposals proposals;
    private final FieldService fields;
    private final FieldOverview overview;
    private final FieldWeather weather;
    private final PeanutAgronomyRadar radar;
    private final OperationsAgent operations;
    private final DemoScenarioService scenarios;
    private final KnowledgeModelClient model;
    private final Clock clock;

    WatchdogService(JdbcClient db,TransactionTemplate transactions,AgentRepository repo,AgentProposals proposals,
                    FieldService fields,FieldOverview overview,FieldWeather weather,PeanutAgronomyRadar radar,
                    OperationsAgent operations,DemoScenarioService scenarios,KnowledgeModelClient model,Clock clock) {
        this.db=db; this.transactions=transactions; this.repo=repo; this.proposals=proposals;
        this.fields=fields; this.overview=overview; this.weather=weather; this.radar=radar;
        this.operations=operations; this.scenarios=scenarios; this.model=model; this.clock=clock;
    }

    private static ResponseStatusException bad(String reason) { return new ResponseStatusException(BAD_REQUEST,reason); }
    private static ResponseStatusException missing() { return new ResponseStatusException(NOT_FOUND,"哨兵规则或事件不存在"); }
    static void writer(HttpServletRequest req) {
        var user=AuthHttp.user(req);
        if (user!=null && !"ADMIN".equals(user.role()) && !"OPERATOR".equals(user.role()))
            throw new ResponseStatusException(FORBIDDEN,"当前账户无权管理哨兵");
    }
    private static void threshold(String metric,JsonNode value) {
        if (value==null || !value.isNumber() || !Double.isFinite(value.asDouble())
                || (!metric.equals("soil_temp_c") && value.asDouble()<0)
                || (metric.equals("aflatoxin_score") && value.asDouble()>100))
            throw bad("请核对监测阈值");
    }

    public long create(JsonNode input,HttpServletRequest request) {
        writer(request);
        if (!input.path("fieldId").isIntegralNumber()) throw bad("请指定地块");
        long id=input.get("fieldId").longValue();
        AuthHttp.requireField(request,id,true);
        var field=fields.get(id);
        String text=input.path("naturalText").asText(input.path("message").asText(""));
        if (!input.has("metric") && text.isBlank()) throw bad("请填写哨兵条件");
        var rule=input.has("metric")?input:model.parseWatchdog(Map.of("message",text,"field_name",field.name(),
                "growth_stage",Objects.toString(field.currentGrowthStage(),"未定生育期")));
        String metric=rule.path("metric").asText(), operator=rule.path("operator").asText();
        String type=rule.path("proposedActionType").asText(),label=rule.path("proposedActionLabel").asText("");
        String name=rule.path("name").asText("");
        int cooldown=rule.path("cooldownHours").asInt(24);
        if (!Set.of("moisture_fc","soil_temp_c","rain_48h_mm","aflatoxin_score").contains(metric)
                || !Set.of("lt","gt","lte","gte").contains(operator)
                || !Set.of("IRRIGATION_TASK","PRESCRIPTION_DRAFT","FARM_EVENT_BATCH").contains(type)
                || name.isBlank() || name.length()>120 || label.isBlank() || cooldown<1
                || rule.hasNonNull("growthStageFilter") && !Set.of("苗期","花针期","结荚期","饱果期","收获期")
                    .contains(rule.get("growthStageFilter").asText())
                || rule.has("cooldownHours") && !rule.get("cooldownHours").isIntegralNumber()
                || rule.has("requireDryWeather12h") && !rule.get("requireDryWeather12h").isBoolean())
            throw bad("请核对哨兵名称、监测条件、冷却时间与动作");
        threshold(metric,rule.get("threshold"));
        ObjectNode condition=rule.deepCopy();
        condition.retain("metric","operator","threshold","growthStageFilter","requireDryWeather12h");
        var template=Map.of("proposedActionType",type,"proposedActionLabel",label);
        return db.sql("""
                INSERT INTO agent_watchdog_rule(field_id,name,natural_text,condition_json,action_template_json,cooldown_hours)
                VALUES (:f,:n,:t,CAST(:c AS jsonb),CAST(:a AS jsonb),:h) RETURNING id
                """).param("f",id).param("n",name).param("t",text.isBlank()?name:text)
                .param("c",condition.toString()).param("a",repo.tree(template).toString()).param("h",cooldown)
                .query(Long.class).single();
    }

    private JsonNode rule(long id,HttpServletRequest request) {
        writer(request);
        var row=db.sql(RULES+" WHERE id=:id AND field_id IS NOT NULL").param("id",id)
                .query((r,n)->repo.parse(r.getString("rule"))).optional().orElseThrow(WatchdogService::missing);
        AuthHttp.requireField(request,row.required("fieldId").longValue(),true);
        return row;
    }
    public JsonNode patch(long id,JsonNode changes,HttpServletRequest request) {
        var row=rule(id,request);
        if (!changes.has("threshold") && !changes.has("enabled")) throw bad("请提供启停状态或阈值");
        if (changes.has("enabled") && !changes.get("enabled").isBoolean()) throw bad("请核对启停状态");
        if (changes.has("threshold")) threshold(row.get("metric").asText(),changes.get("threshold"));
        db.sql("""
                UPDATE agent_watchdog_rule SET enabled=coalesce(:enabled,enabled),
                    condition_json=condition_json || CAST(:delta AS jsonb) WHERE id=:id AND field_id=:f
                """).param("id",id).param("f",row.get("fieldId").longValue())
                .param("enabled",changes.has("enabled")?changes.get("enabled").booleanValue():null)
                .param("delta",changes.has("threshold")?repo.tree(Map.of("threshold",changes.get("threshold"))).toString():"{}").update();
        return rule(id,request);
    }
    public void delete(long id,HttpServletRequest request) {
        var row=rule(id,request);
        long field=row.required("fieldId").longValue();
        transactions.executeWithoutResult(tx->{
            var locked=db.sql("SELECT id FROM agent_watchdog_rule WHERE id=:id AND field_id=:f FOR UPDATE")
                    .param("id",id).param("f",field).query(Long.class).optional();
            if (locked.isEmpty()) return;
            db.sql("""
                    UPDATE agent_action_audit a SET status='REJECTED',decided_at=now(),
                        veto_reason='关联的哨兵规则已删除'
                    FROM agent_watchdog_event e WHERE e.rule_id=:rule AND e.field_id=:field
                        AND a.id=e.action_audit_id AND a.field_id=:field AND a.status='PENDING'
                    """).param("rule",id).param("field",field).update();
            db.sql("DELETE FROM agent_watchdog_rule WHERE id=:id AND field_id=:f").param("id",id)
                    .param("f",field).update();
        });
    }
    public void acknowledge(long id,HttpServletRequest request) {
        writer(request);
        long field=db.sql("SELECT field_id FROM agent_watchdog_event WHERE id=:id").param("id",id)
                .query(Long.class).optional().orElseThrow(WatchdogService::missing);
        AuthHttp.requireField(request,field,true);
        db.sql("UPDATE agent_watchdog_event SET acknowledged=true WHERE id=:id AND field_id=:f")
                .param("id",id).param("f",field).update();
    }
    public Map<String,?> list(Long field,HttpServletRequest request) {
        var scope=AuthHttp.fields(request);
        if (field!=null) { AuthHttp.requireField(request,field,false); scope=List.of(field); }
        if (scope!=null && scope.isEmpty()) return Map.of("rules",List.of(),"events",List.of());
        var filter=scope==null?" field_id IS NOT NULL":" field_id IN (:fields)";
        Map<String,?> params=scope==null?Map.of():Map.of("fields",scope);
        var rules=db.sql(RULES+" WHERE "+filter+" ORDER BY id DESC").params(params)
                .query((r,n)->repo.parse(r.getString("rule"))).list();
        var events=db.sql(EVENTS+" WHERE NOT acknowledged AND "+filter+" ORDER BY e.id DESC")
                .params(params).query((r,n)->repo.parse(r.getString(1))).list();
        return Map.of("rules",rules,"events",events);
    }

    static boolean matches(JsonNode rule,String stage,Double value,boolean dry) {
        if (value==null || !Double.isFinite(value) || rule.path("requireDryWeather12h").asBoolean() && !dry
                || rule.hasNonNull("growthStageFilter") && !rule.get("growthStageFilter").asText().equals(stage)) return false;
        int c=BigDecimal.valueOf(value).compareTo(rule.required("threshold").decimalValue());
        return switch (rule.required("operator").asText()) {
            case "lt" -> c<0;
            case "lte" -> c<=0;
            case "gt" -> c>0;
            case "gte" -> c>=0;
            default -> false;
        };
    }

    public Map<String,?> evaluate(HttpServletRequest request) {
        writer(request);
        return evaluate(AuthHttp.fields(request),scenarios.snapshot());
    }
    private Map<String,?> evaluate(List<Long> scope,DemoScenarioService.Scenario scenario) {
        return scenarios.with(scenario,()->{
            var events=new ArrayList<JsonNode>();
            if (scope==null || !scope.isEmpty()) {
                var sql=db.sql("SELECT id FROM agent_watchdog_rule WHERE enabled AND field_id IS NOT NULL"
                        +(scope==null?"":" AND field_id IN (:fields)")+" ORDER BY id");
                if (scope!=null) sql.param("fields",scope);
                for (long id:sql.query(Long.class).list()) {
                    var event=transactions.execute(tx->trigger(id,scenarios.status().code()));
                    if (event!=null) events.add(event);
                }
            }
            return Map.of("events",events,"actions",events.stream().map(e->e.required("action")).filter(action->!action.isNull()).toList());
        });
    }

    private JsonNode trigger(long id,String scene) {
        var rule=db.sql(RULES+" WHERE enabled AND id=:id FOR UPDATE SKIP LOCKED").param("id",id)
                .query((r,n)->repo.parse(r.getString("rule"))).optional().orElse(null);
        if (rule==null) return null;
        boolean cooling=db.sql("""
                SELECT EXISTS(SELECT 1 FROM agent_watchdog_event WHERE rule_id=:id AND scenario_key=:scene
                    AND triggered_at>now()-make_interval(hours=>:hours))
                """).param("id",id).param("scene",scene).param("hours",rule.get("cooldownHours").intValue())
                .query(Boolean.class).single();
        if (cooling) return null;
        long fieldId=rule.get("fieldId").longValue();
        var field=fields.get(fieldId);
        String metric=rule.get("metric").textValue();
        Double value=switch (metric) {
            case "moisture_fc" -> {
                var soil=overview.metrics(List.of(fieldId)).getFirst();
                yield soil.moistureStale()?null:soil.relativeFcPct();
            }
            case "soil_temp_c" -> {
                var soil=overview.metrics(List.of(fieldId)).getFirst();
                yield soil.soilTempStale()?null:soil.soilTempC();
            }
            case "rain_48h_mm" -> weather.precipitationMm48h(fieldId);
            case "aflatoxin_score" -> (double)radar.read(fieldId).aflatoxin().score();
            default -> throw bad("未知监测指标");
        };
        boolean dry=rule.path("requireDryWeather12h").asBoolean() && weather.dryNext12Hours(fieldId);
        if (!matches(rule,field.currentGrowthStage(),value,dry)) return null;
        var card=proposals.watchdogAction(field,rule,operations,scenarios.active(),LocalDate.now(clock.withZone(Agronomy.ZONE)));
        ObjectNode snapshot=rule.deepCopy();
        if (card==null) snapshot.put("advisory",AgentProposals.LOW_FLOW_MESSAGE);
        else repo.insertAction(null,scene,card);
        snapshot.put("value",value).put("growthStage",field.currentGrowthStage());
        if (rule.path("requireDryWeather12h").asBoolean()) snapshot.put("dryWeather12h",dry);
        long event=db.sql("""
                INSERT INTO agent_watchdog_event(rule_id,field_id,scenario_key,snapshot_json,action_audit_id)
                VALUES(:rule,:field,:scene,CAST(:snapshot AS jsonb),:action) RETURNING id
                """).param("rule",id).param("field",fieldId).param("scene",scene)
                .param("snapshot",snapshot.toString()).param("action",card==null?null:card.id()).query(Long.class).single();
        db.sql("UPDATE agent_watchdog_rule SET last_triggered_at=now() WHERE id=:id").param("id",id).update();
        return db.sql(EVENTS+" WHERE e.id=:id").param("id",event).query((r,n)->repo.parse(r.getString(1))).single();
    }

    @Scheduled(fixedDelay=60000,initialDelay=60000)
    public void poll() { inspect(scenarios.snapshot()); }

    @EventListener
    public void inspect(DemoScenarioService.Scenario scenario) {
        try { evaluate(null,scenario); }
        catch (RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(WatchdogService.class).debug("哨兵巡检失败",ex);
        }
    }
}
