package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.*;
import com.peanut.module.knowledge.KnowledgeModelClient;
import jakarta.validation.constraints.*;
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;
import java.util.function.BiConsumer;
import org.springframework.stereotype.Service;

@Service
class AgriAgentOrchestrator {
    record Chat(@Positive long fieldId, UUID sessionId, @NotBlank @Size(max=8000) String message, AgentStrategyMode strategyMode) {}
    private final FieldService fields;
    private final DemoScenarioService scenarios;
    private final PeanutYieldService yields;
    private final ScoutAgent scout;
    private final AgronomistAgent agronomist;
    private final OperationsAgent operations;
    private final EconomistAgent economist;
    private final CoordinatorAgent coordinator;
    private final KnowledgeModelClient model;
    private final AgentRepository repo;
    private final AgentProposals proposals;
    private final Clock clock;
    private final FleetSchedulerEngine fleet;
    private final FieldMemoryService memories;

    AgriAgentOrchestrator(FieldService fields,DemoScenarioService scenarios,PeanutYieldService yields,ScoutAgent scout,
                          AgronomistAgent agronomist,OperationsAgent operations,EconomistAgent economist,
                          CoordinatorAgent coordinator,KnowledgeModelClient model,AgentRepository repo,
                          AgentProposals proposals,Clock clock,FleetSchedulerEngine fleet,FieldMemoryService memories) {
        this.memories=memories;
        this.fleet=fleet;
        this.proposals=proposals; this.clock=clock;
        this.fields=fields; this.scenarios=scenarios; this.yields=yields; this.scout=scout; this.agronomist=agronomist;
        this.operations=operations; this.economist=economist; this.coordinator=coordinator; this.model=model; this.repo=repo;
    }
    Map<String,Object> status() {
        return Map.of("llm",model.agentStatus(),"scenario",scenarios.status(),"strategyModes",Arrays.stream(AgentStrategyMode.values())
                .map(m -> Map.of("key",m.name(),"description",m.description)).toList());
    }
    AgentRepository.Session prepare(Chat chat, AuthService.User user) {
        if (user != null) user.checkField(chat.fieldId());
        var previous = chat.sessionId() == null ? null : repo.access(chat.sessionId(),user);
        if (previous != null && previous.fieldId() != chat.fieldId()) throw AgentRepository.missing();
        var mode = chat.strategyMode() != null ? chat.strategyMode() : previous == null ? AgentStrategyMode.BALANCED : previous.strategyMode();
        return new AgentRepository.Session(previous == null ? UUID.randomUUID() : previous.id(), chat.fieldId(), mode);
    }
    void stream(Chat chat, AgentRepository.Session session, Long owner, BiConsumer<String,Object> emit) {
        stream(chat,session,owner,emit,List.of(session.fieldId()));
    }

    void stream(Chat chat, AgentRepository.Session session, Long owner, BiConsumer<String,Object> emit,List<Long> scope) {
        stream(chat,session,owner,emit,scope,false);
    }

    void streamForUser(Chat chat, AgentRepository.Session session, AuthService.User user,
                       BiConsumer<String,Object> emit,List<Long> scope) {
        stream(chat,session,AgentRepository.owner(user),emit,scope,user!=null && "VIEWER".equals(user.role()));
    }

    private void stream(Chat chat, AgentRepository.Session session, Long owner, BiConsumer<String,Object> emit,List<Long> scope,
                        boolean readOnly) {
        if (readOnly) emit.accept("stage",Map.of("sessionId",session.id(),"message","只读分析，建议不会进入审批队列"));
        consult(chat,session,owner,emit,null,System.nanoTime(),scope,readOnly);
    }

    long consult(Chat chat, AgentRepository.Session session, Long owner, BiConsumer<String,Object> emit,
                 ObjectNode vision,long start) {
        return consult(chat,session,owner,emit,vision,start,List.of(session.fieldId()),false);
    }

    private long consult(Chat chat, AgentRepository.Session session, Long owner, BiConsumer<String,Object> emit,
                         ObjectNode vision,long start,List<Long> scope,boolean readOnly) {
        long id = session.fieldId();
        var mode = session.strategyMode();
        var scene = scenarios.status();
        emit.accept("stage",Map.of("sessionId",session.id(),"scenarioKey",scene.code(),"message","正在核对地块和沙盘数据"));
        var field = fields.get(id);
        var stage = Objects.toString(field.currentGrowthStage(),"未定生育期");
        var intent = model.parseAgentIntent(Map.of("message",chat.message(),"field_name",field.name(),"growth_stage",stage));
        String question=chat.message();
        if (vision!=null) {
            question=(vision.hasNonNull("topPestName") ? "花生实拍检出"+vision.get("topPestName").asText()+"，防治与用药安全。"
                    : "花生叶片实拍未检出明确目标，如何复查？")+question;
            ObjectNode detected=intent.deepCopy();
            intent=detected.put("intent","PEST_CHECK").put("requestedLayer","pest").put("spatialRequested",true);
        }
        var intentKey = intent.required("intent").textValue();
        var today=LocalDate.now(clock.withZone(Agronomy.ZONE));
        var spatial=proposals.spatial(field,intent);
        boolean note="MEMORY_NOTE".equals(intentKey);
        if ("FLEET_SCHEDULE".equals(intentKey) || "WATCHDOG_SETUP".equals(intentKey) || note) {
            var trace=new LinkedHashMap<String,Object>();
            trace.put("scenario",scene); trace.put("intent",intent); trace.put("expertSteps",List.of());
            trace.put("ragPassages",List.of()); trace.put("grounded",true);
            emit.accept("trace",trace);
            List<AgentProposals.Card> cards;
            ObjectNode result;
            if ("FLEET_SCHEDULE".equals(intentKey)) {
                var scheduled=fleet.schedule(scope,limit(intent,"total_budget_yuan"),limit(intent,"max_pump_hours"),
                        mode,intent.path("mentions_heavy_irrigation").asBoolean(),scene.active(),today,!readOnly);
                var plan=scheduled.plan();
                cards=scheduled.cards();
                spatial=scheduled.spatial();
                emit.accept("fleet_plan",plan);
                emit.accept("actions",cards); emit.accept("spatial",spatial); emit.accept("sources",List.of());
                var received=new AnswerEvents(emit);
                var done=model.synthesizeAgent(Map.of("message",question,"fleetPlan",plan),received::accept);
                received.verify(done);
                trace.put("meta",received.meta);
                trace.put("grounded",done.required("grounded").booleanValue());
                result=done.deepCopy();
                result.set("fleetPlan",repo.tree(plan));
            } else {
                var parsed=note?intent:model.parseWatchdog(Map.of("message",question,"field_name",field.name(),"growth_stage",stage));
                cards=readOnly?List.of():note?List.of(proposals.memory(id,intent)):
                        parsed.path("valid").asBoolean()?List.of(proposals.watchdog(id,question,parsed)):List.of();
                var answer=note?(readOnly?"建议记忆：":"已整理地块记忆，确认后保存：")+intent.required("memoryContent").asText():
                        !parsed.path("valid").asBoolean()?parsed.required("reason").asText():"已拟定哨兵规则："+parsed.required("name").asText()
                        +(readOnly?"。当前会话仅展示建议。":"。确认后开始监测，命中时仅起草待审批单。");
                emit.accept("actions",cards); emit.accept("spatial",spatial); emit.accept("sources",List.of());
                result=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                        .put("provider","deterministic").put("model",note?"memory":"watchdog").put("fallbackUsed",false);
                emit.accept("meta",result.deepCopy()); emit.accept("delta",Map.of("text",answer));
                result.put("answer",answer).put("grounded",true).putArray("sources");
            }
            long turn=repo.save(chat,session,owner,scene.code(),intentKey,trace,null,result,
                    (int)((System.nanoTime()-start)/1_000_000),cards,spatial);
            emit.accept("done",result.put("sessionId",session.id().toString()).put("turnId",turn));
            return turn;
        }
        if ("FARM_LOG".equals(intentKey)) {
            var parsed=model.parseAgentEvents(new EventInput(chat.message(),field.name(),today.toString(),field.areaMu()));
            var events=parsed.required("events");
            boolean hasEvents=events.isArray() && !events.isEmpty();
            var cards=!readOnly && hasEvents ? List.of(proposals.batch(id,events)) : List.<AgentProposals.Card>of();
            var trace=Map.of("scenario",scene,"intent",intent,"safetyVeto",false,"conflicts",List.of(),
                    "expertSteps",List.of(),"ragPassages",List.of(),"grounded",hasEvents);
            emit.accept("trace",trace);
            emit.accept("what_if",com.fasterxml.jackson.databind.node.NullNode.instance);
            emit.accept("actions",cards);
            emit.accept("spatial",spatial);
            emit.accept("sources",List.of());
            var answer=!hasEvents ? "未识别到已完成的农事，请补充作业内容和日期。"
                    : "已拆分 "+events.size()+" 条农事，"+(readOnly?"仅供核对。":"待审批后入账。")+"请核对日期、费用及产品标签标明的安全间隔期。";
            var result=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("provider","deterministic").put("model","farm-log").put("fallbackUsed",false);
            emit.accept("meta",result.deepCopy());
            emit.accept("delta",Map.of("text",answer));
            result.put("answer",answer).put("grounded",hasEvents).putArray("sources");
            long turn=repo.save(chat,session,owner,scene.code(),intentKey,trace,null,result,
                    (int)((System.nanoTime()-start)/1_000_000),cards,spatial);
            emit.accept("done",result.put("sessionId",session.id().toString()).put("turnId",turn));
            return turn;
        }
        var budgetNode = intent.required("budget_yuan_per_mu");
        var budget = budgetNode.isNull() ? null : budgetNode.decimalValue();
        var base = yields.evaluate(id);
        var observations = scout.read(id,base);
        boolean heavy = intent.required("mentions_heavy_irrigation").asBoolean() || chat.message().contains("强行灌溉");
        boolean irrigation = "IRRIGATION_PLAN".equals(intentKey)
                || intent.path("requested_action").asText().matches(".*(浇水|灌溉|补水|滴灌|漫灌|浇透|灌水).*");
        var agro = agronomist.read(field,question,heavy,irrigation,observations.data(),base);
        var devices = operations.devices(id);
        var money = economist.compare(base,observations.data(),agro,mode,budget,
                vision != null || budget != null || "BUDGET_COMPARE".equals(intentKey) || scene.active() || "high".equals(agro.radar().aflatoxin().level()),
                field.areaMu() != null && field.areaMu().signum() > 0);
        var ops = operations.preview(field,mode,money.whatIf().recommended(),devices,observations.data().sprayWindow());
        var notes=memories.active(id);
        var steps = List.of(observations.step(),agro.step().withMemories(notes),ops.step().withMemories(notes),money.step());
        var conflicts = new ArrayList<>(coordinator.arbitrate(observations.data(),agro,money,budget,mode));
        if (vision!=null && !vision.path("intervals").isEmpty()) {
            var reminders=new StringJoiner("；");
            vision.get("intervals").forEach(item->reminders.add(item.asText()));
            conflicts.add(new CoordinatorAgent.ConflictArbitration("植保与用药安全间隔",List.of("agronomist","operations"),
                    reminders.toString(),"先核对田间症状、产品标签与采收安全间隔，复核作用机制轮换，避免重复用药。"));
        }
        var trace = new LinkedHashMap<String,Object>(Map.of("expertSteps",steps,"conflicts",conflicts,"safetyVeto",agro.safety().blocked(),
                "level",agro.safety().level(),"safety",agro.safety(),
                "scenario",scene,"intent",intent,"ragPassages",agro.passages(),"proposedActionPreview",ops.proposedActionPreview()));
        if (vision!=null) trace.put("vision",vision);
        var comparison = Map.of("whatIf",money.whatIf(),"options",money.options());
        emit.accept("trace",trace);
        emit.accept("what_if",comparison);
        List<AgentProposals.Card> cards;
        if (readOnly) {
            cards=List.of();
        } else if (vision==null || agro.safety().blocked()) {
            var preview=ops.proposedActionPreview();
            cards=proposals.propose(field,chat.message(),agro,preview,today,scene.active(),mode);
            if (cards.isEmpty() && "IRRIGATION_AND_CALCIUM".equals(preview.action())) {
                emit.accept("stage",Map.of("sessionId",session.id(),"message",AgentProposals.LOW_FLOW_MESSAGE));
                trace.put("actionAdvisory",AgentProposals.LOW_FLOW_MESSAGE);
            }
        } else if (vision.hasNonNull("topPestCode")) {
            cards=List.of(proposals.draft(field,true,vision.get("topPestCode").asText(),
                    field.name()+" · "+vision.get("topPestName").asText()+"精准植保"));
        } else cards=List.of();
        emit.accept("actions",cards);
        emit.accept("spatial",spatial);
        emit.accept("sources",agro.passages());
        var evidence = new LinkedHashMap<String,Object>();
        evidence.put("message",question);
        if (!notes.isEmpty()) {
            String summary=String.join("；",notes);
            int length=Math.min(160,summary.codePointCount(0,summary.length()));
            evidence.put("activeMemories",summary.substring(0,summary.offsetByCodePoints(0,length)));
        }
        if (vision!=null) evidence.put("vision",vision.deepCopy().without(List.of("detections","imageUrl","imageWidth","imageHeight")));
        evidence.put("fieldProfile",Map.of("id",id,"name",field.name(),"growthStage",stage));
        evidence.put("scenario",scene); evidence.put("strategyMode",mode); evidence.put("expertSteps",steps);
        evidence.put("conflicts",conflicts); evidence.put("safetyVeto",agro.safety()); evidence.putAll(comparison);
        evidence.put("ragPassages",agro.passages()); evidence.put("history",chat.sessionId() == null ? List.of() : repo.recent(session.id()));
        var received = new AnswerEvents(emit);
        JsonNode done = model.synthesizeAgent(evidence,received::accept);
        received.verify(done);
        var replay = new LinkedHashMap<String,Object>(trace);
        replay.put("meta",received.meta);
        replay.put("grounded",done.required("grounded").booleanValue());
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        long turn = repo.save(chat,session,owner,scene.code(),intentKey,replay,comparison,done,(int)((System.nanoTime()-start)/1_000_000),cards,spatial);
        ObjectNode result = done.deepCopy();
        result.put("sessionId",session.id().toString()).put("turnId",turn);
        emit.accept("done",result);
        return turn;
    }

    private static java.math.BigDecimal limit(JsonNode intent,String key) {
        return intent.hasNonNull(key)?intent.get(key).decimalValue():null;
    }

    record EventInput(String message,String field_name,String today_date,java.math.BigDecimal area_mu) {}

    static class AnswerEvents {
        private final BiConsumer<String,Object> emit;
        private final StringBuilder text = new StringBuilder();
        private JsonNode meta;

        AnswerEvents(BiConsumer<String,Object> emit) { this.emit = emit; }

        void accept(String event, JsonNode data) {
            if (event.equals("meta") && meta == null) meta = data;
            else if (event.equals("delta") && meta != null && data.path("text").isTextual())
                text.append(data.get("text").textValue());
            else throw new IllegalStateException("模型事件顺序或内容无效");
            emit.accept(event,data);
        }

        void verify(JsonNode done) {
            if (meta == null || text.isEmpty() || !text.toString().equals(done.required("answer").textValue())
                    || !meta.required("provider").equals(done.required("provider"))
                    || !meta.required("model").equals(done.required("model")) || !done.required("sources").isArray()
                    || !done.required("grounded").isBoolean())
                throw new IllegalStateException("模型返回的轮次不完整");
        }
    }
}
