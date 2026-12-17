package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.peanut.module.field.*;
import com.peanut.module.knowledge.KnowledgeModelClient;
import com.peanut.module.patrol.PatrolService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class AgentToolExecutor {
    private final JdbcClient db;
    private final FieldOverview overview;
    private final FieldWeather weather;
    private final PatrolService patrol;
    private final KnowledgeModelClient model;
    private final PeanutYieldService yields;
    private final ScoutAgent scout;
    private final AgronomistAgent agronomist;
    private final EconomistAgent economist;
    private final OperationsAgent operations;
    private final AgentProposals proposals;
    private final FleetSchedulerEngine fleet;

    AgentToolExecutor(JdbcClient db,FieldOverview overview,FieldWeather weather,PatrolService patrol,
                      KnowledgeModelClient model,PeanutYieldService yields,ScoutAgent scout,AgronomistAgent agronomist,
                      EconomistAgent economist,OperationsAgent operations,AgentProposals proposals,FleetSchedulerEngine fleet) {
        this.db=db;
        this.overview=overview;
        this.weather=weather;
        this.patrol=patrol;
        this.model=model;
        this.yields=yields;
        this.scout=scout;
        this.agronomist=agronomist;
        this.economist=economist;
        this.operations=operations;
        this.proposals=proposals;
        this.fleet=fleet;
    }

    static final Pattern HEAVY=Pattern.compile("大水浇透|大水漫灌|漫灌|狠狠浇|大水灌|满灌|强行灌溉");
    static final String IRRIGATION="draft_irrigation_task";

    static final class Turn {
        final FieldVO field;
        final long id;
        final String stage;
        final String question;
        final LocalDate today;
        final List<Long> scope;
        final AgentStrategyMode mode;
        final boolean demo,readOnly,heavy;
        final List<AgentProposals.Card> cards=new ArrayList<>();
        final List<KnowledgeModelClient.Hit> ragPassages=new ArrayList<>();
        final List<Map<String,Object>> toolSteps=new ArrayList<>();
        final Map<String,Object> trace=new LinkedHashMap<>();
        AgentProposals.Spatial spatialDirective;
        FleetSchedulerEngine.FleetPlan fleetPlan;
        Map<String,Object> whatIf;
        String veto;
        boolean checked;
        final Map<String,Object> completed=new HashMap<>();

        Turn(FieldVO field,String question,LocalDate today,List<Long> scope,AgentStrategyMode mode,boolean demo,boolean readOnly) {
            this.field=field;
            this.id=field.id();
            this.stage=Objects.toString(field.currentGrowthStage(),"未定生育期");
            this.question=question;
            this.today=today;
            this.scope=scope;
            this.mode=mode;
            this.demo=demo;
            this.readOnly=readOnly;
            heavy=HEAVY.matcher(question.replaceAll("\\s+","")).find();
            trace.put("toolSteps",toolSteps);
            trace.put("ragPassages",ragPassages);
            trace.put("safetyVeto",false);
        }

        Object add(AgentProposals.Card card) {
            cards.add(card);
            return Map.of("action",card.actionType(),"status",card.status(),"parameters",card.proposedPayload());
        }
    }

    Object execute(Turn t,String name,JsonNode args) {
        String key=name+args;
        if (t.completed.containsKey(key)) return t.completed.get(key);
        Object result=switch (name) {
            case "get_field_live_status" -> live(t);
            case "get_recent_pests_and_events" -> recent(t);
            case "search_agronomy_knowledge" -> search(t,args.get("query").asText());
            case "evaluate_yield_and_economics" -> economics(t,limit(args,"budget_yuan_per_mu"));
            case "plan_multi_field_schedule" -> {
                var schedule=fleet.schedule(t.scope,limit(args,"total_budget_yuan"),limit(args,"max_pump_hours"),
                        t.mode,t.heavy,t.demo,t.today,!t.readOnly);
                t.fleetPlan=schedule.plan();
                t.spatialDirective=schedule.spatial();
                if (!t.readOnly) schedule.cards().stream()
                        .filter(c->t.veto==null || c.fieldId()!=t.id || !"IRRIGATION_TASK".equals(c.actionType()))
                        .forEach(t.cards::add);
                yield schedule.plan();
            }
            case "locate_on_map" -> {
                t.spatialDirective=proposals.spatial(t.field,node(t).put("spatialRequested",true)
                        .put("requestedLayer",args.path("layer").textValue()));
                yield t.spatialDirective;
            }
            case IRRIGATION -> irrigation(t,args,false);
            default -> t.readOnly?"只读用户不能起草审批单":draft(t,name,args);
        };
        t.completed.put(key,result);
        return result;
    }

    private Object live(Turn t) {
        var soil=overview.metrics(List.of(t.id)).getFirst();
        var forecast=weather.daily(t.id,t.stage,null);
        var data=new LinkedHashMap<String,Object>();
        data.put("profile",fieldProfile(t.id,t.field,t.stage));
        data.put("metrics",soil);
        data.put("moistureAssessment",moistureAssessment(t.stage,soil));
        if (forecast!=null) {
            data.put("days",forecast.days().stream().limit(3).toList());
            data.put("sprayWindow",forecast.spray());
            data.put("flightWindow",forecast.flight());
        }
        data.put("alerts",rows(t,"""
                SELECT id AS "alertId",title,message,severity,status,source FROM iot_alert
                WHERE field_id=:field AND status IN ('active','acknowledged') ORDER BY last_triggered_at DESC
                """));
        return data;
    }

    private List<Map<String,Object>> rows(Turn t,String sql) {
        return db.sql(sql).param("field",t.id).query().listOfRows();
    }

    private Object recent(Turn t) {
        return Map.of("detections",rows(t,"""
                SELECT id AS "detectionId",coalesce(expert_pest_name,expert_boxes->0->>'name',detections->0->>'name') AS "pestName",
                       severity,is_simulated AS "simulated",expert_status AS "reviewStatus",created_at
                FROM pest_detection WHERE field_id=:field AND created_at>=now()-interval '14 days' ORDER BY created_at DESC
                """),"events",rows(t,"""
                SELECT event_type,event_date,remark FROM farm_event
                WHERE field_id=:field AND event_date BETWEEN current_date-29 AND current_date ORDER BY event_date DESC
                """),"intervals",rows(t,"""
                SELECT content,expires_at FROM agent_field_memory WHERE field_id=:field AND active
                AND memory_type='PESTICIDE_INTERVAL' AND (expires_at IS NULL OR expires_at>now())
                """));
    }

    private Object search(Turn t,String query) {
        var found=model.search(query,Objects.toString(t.field.variety(),""),t.stage);
        var hits=found.hits().stream().filter(KnowledgeModelClient.Hit::passedThreshold)
                .sorted(Comparator.comparingDouble(KnowledgeModelClient.Hit::score).reversed()).limit(4).toList();
        for (var hit:hits) if (t.ragPassages.stream().noneMatch(h->h.id()==hit.id())) t.ragPassages.add(hit);
        return hits;
    }

    private Object economics(Turn t,BigDecimal budget) {
        var base=yields.evaluate(t.id);
        var reading=scout.read(t.id,base).data();
        var agro=agronomist.read(t.field,null,t.heavy,false,reading,base);
        var result=economist.compare(base,reading,agro,t.mode,budget,true,t.field.areaMu()!=null && t.field.areaMu().signum()>0);
        t.whatIf=Map.of("whatIf",result.whatIf(),"options",result.options());
        return result.options().stream().map(o->Map.of("方案",o.label(),"预计亩产公斤",Objects.toString(o.yieldKgPerMu(),"未知"),
                "每亩花费元",o.costYuanPerMu(),"每亩少损失元",o.savedYuanPerMu(),"可行",o.feasible(),
                "预算内",o.withinBudget(),"建议",o.recommended())).toList();
    }

    Object irrigation(Turn t,JsonNode args,boolean checkOnly) {
        if (t.checked && t.veto!=null) return t.veto;
        var base=yields.evaluate(t.id);
        var reading=scout.read(t.id,base).data();
        var agro=agronomist.read(t.field,null,t.heavy || args.path("mentions_heavy_irrigation").asBoolean(),true,reading,base);
        var safety=agro.safety();
        t.checked=true;
        t.trace.put("level",safety.level());
        if (safety.blocked()) {
            t.trace.put("safety",Map.of("reasons",safety.reasons(),"alternative",safety.alternative()));
            String reasons=String.join("；",safety.reasons()).replaceAll("[。；]+$","");
            return block(t,reasons+"。"+safety.alternative());
        }
        if (checkOnly || t.readOnly) return "仅核对了安全条件，未起草任务";
        var cards=proposals.directIrrigation(t.field,limit(args,"water_m3_per_mu"),args.path("mode").textValue(),
                agro,operations,t.demo,t.today,t.mode,reading);
        if (cards.isEmpty()) return AgentProposals.LOW_FLOW_MESSAGE;
        var card=cards.getFirst();
        var payload=(ObjectNode)card.proposedPayload();
        var concentration=payload.at("/fertilizer/concentrationPct");
        if (concentration.isNumber() && concentration.decimalValue().compareTo(payload.required("maxConcentrationPct").decimalValue())>0)
            return block(t,"肥液浓度超过上限，请先稀释或分次施用。");
        if (args.has("duration_min")) {
            int minutes=args.get("duration_min").intValue();
            if (minutes<payload.path("durationMin").asInt()) return "该时长不足以安全输送所需水量，请延长时长或减少水量";
            payload.put("durationMin",minutes);
        }
        return t.add(card);
    }

    Object block(Turn t,String reason) {
        if (t.veto!=null) return t.veto;
        t.checked=true;
        t.veto="**先别灌水。** "+reason;
        t.trace.put("safetyVeto",true);
        t.trace.putIfAbsent("safety",Map.of("reasons",List.of(reason),"alternative","先核实现场条件，再考虑小水滴灌。"));
        t.trace.put("level","BLOCK");
        t.trace.put("vetoReason",reason);
        t.cards.removeIf(c->c.fieldId()==t.id && c.actionType().equals("IRRIGATION_TASK"));
        if (!t.readOnly) t.cards.add(proposals.card("VETOED_BLOCKED",node(t).put("message",t.question),reason));
        return t.veto;
    }

    private static ObjectNode node(Turn t) {
        return JsonNodeFactory.instance.objectNode().put("fieldId",t.id);
    }

    private Object draft(Turn t,String name,JsonNode a) {
        String title=a.path("title").textValue();
        return switch (name) {
            case "draft_prescription_map" -> {
                boolean spray="spray".equals(a.path("map_type").asText());
                var reading=spray?scout.read(t.id,yields.evaluate(t.id)).data():null;
                var card=proposals.directPrescription(t.field,spray,title,reading);
                if (spray && a.has("target_pest_code"))
                    ((ObjectNode)card.proposedPayload()).put("targetPestCode",a.get("target_pest_code").asText());
                yield t.add(card);
            }
            case "draft_patrol_mission" -> {
                var card=proposals.patrolMission(t.field,a.path("task_name").textValue(),a.path("purpose").textValue(),
                        weather.daily(t.id,t.stage,null),patrol.pickAvailableDroneId(t.id).orElse(null));
                ((ObjectNode)card.proposedPayload()).put("autoLaunch",a.path("auto_launch").asBoolean());
                yield t.add(card);
            }
            case "handle_alert" -> {
                long id=a.get("alert_id").longValue();
                String action=a.get("action").asText();
                var status=db.sql("SELECT status FROM iot_alert WHERE field_id=:field AND id=:id")
                        .param("field",t.id).param("id",id).query(String.class).optional().orElse("");
                if (!status.equals("active") && !(status.equals("acknowledged") && action.equals("resolve")))
                    yield "当前地块没有符合条件的告警";
                yield t.add(proposals.card("ALERT_RESOLVE",node(t).put("alertId",id).put("alertAction",action)
                        .put("note",a.path("note").textValue()),null));
            }
            case "review_pest_detection" -> {
                long id=a.get("detection_id").longValue();
                if (db.sql("SELECT id FROM pest_detection WHERE field_id=:field AND id=:id AND expert_status='unreviewed'")
                        .param("field",t.id).param("id",id).query(Long.class).optional().isEmpty())
                    yield "当前地块没有该待复核检出";
                yield t.add(proposals.card("PEST_REVIEW",node(t).put("detectionId",id).put("reviewStatus",a.get("status").asText())
                        .put("advice",a.path("advice").textValue()),null));
            }
            case "record_farm_events" -> {
                var events=model.parseAgentEvents(new EventInput(a.get("description").asText(),t.field.name(),
                        t.today.toString(),t.field.areaMu())).path("events");
                yield events.isArray() && !events.isEmpty()?t.add(proposals.batch(t.id,events)):"未能识别农事，请补充日期和作业内容";
            }
            case "generate_growth_report" -> t.add(proposals.growthReport(t.field,
                    LocalDate.parse(a.path("report_date").asText(t.today.toString())),title));
            case "save_memory_or_watchdog" -> {
                String content=a.get("content").asText();
                if ("memory".equals(a.get("kind").asText()))
                    yield t.add(proposals.memory(t.id,node(t).put("memoryType","AGRONOMY_NOTE")
                            .put("memoryTitle",Objects.toString(title,"地块记忆")).put("memoryContent",content)));
                var parsed=model.parseWatchdog(Map.of("message",content,"field_name",t.field.name(),"growth_stage",t.stage));
                yield parsed.path("valid").asBoolean()?t.add(proposals.watchdog(t.id,content,parsed)):parsed.path("reason").asText("请补充触发条件");
            }
            default -> "工具不存在";
        };
    }

    static Map<String,Object> fieldProfile(long id, FieldVO field, String stage) {
        var profile = new LinkedHashMap<String,Object>();
        profile.put("id",id);
        profile.put("name",field.name());
        profile.put("crop","花生");
        profile.put("growthStage",stage);
        profile.put("fieldCapacityVwc",field.fieldCapacityVwc());
        profile.put("varietyCycleDays",field.varietyCycleDays());
        profile.put("growthStageSource",field.growthStageSource());
        profile.put("calibratedGrowthStage",field.calibratedGrowthStage());
        profile.put("calibratedStageAt",field.calibratedStageAt());
        profile.put("calibrationDaysRemaining",field.calibrationDaysRemaining());
        profile.put("remark",field.remark());
        if (field.variety() != null && !field.variety().isBlank()) profile.put("variety",field.variety());
        if (field.areaMu() != null) profile.put("areaMu",field.areaMu());
        if (field.soilType() != null && !field.soilType().isBlank()) profile.put("soilType",field.soilType());
        if (field.sowDate() != null) profile.put("sowDate",field.sowDate().toString());
        if (field.daysAfterSow() != null) profile.put("daysAfterSow",field.daysAfterSow());
        if (field.ownerName() != null && !field.ownerName().isBlank()) profile.put("ownerName",field.ownerName());
        return profile;
    }

    private static BigDecimal limit(JsonNode intent,String key) {
        return intent.path(key).isNumber()?intent.get(key).decimalValue():null;
    }

    private static String moistureAssessment(String stage, FieldOverview.Metrics reading) {
        if (reading == null || reading.relativeFcPct() == null) {
            return "墒情缺测，请以现场手握成团复核为准";
        }
        double fc = reading.relativeFcPct();
        var range = Agronomy.moistureRange(stage);
        String verdict = fc < range.min() ? "偏干（低于适宜下限，不可说成适宜或偏湿）"
                : fc > range.max() ? "偏湿（高于适宜上限，不可说成符合适宜范围）"
                : "适宜（位于适宜区间内）";
        return String.format(Locale.ROOT,"%.1f%% FC（%s），%s适宜区间 %d–%d%% FC，判定：%s",
                fc,Objects.toString(reading.moistureSource(),"观测"),stage,range.min(),range.max(),verdict);
    }

    record EventInput(String message,String field_name,String today_date,java.math.BigDecimal area_mu) {}
}
