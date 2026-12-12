package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.*;
import com.peanut.module.knowledge.KnowledgeModelClient;
import jakarta.validation.constraints.*;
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

    AgriAgentOrchestrator(FieldService fields,DemoScenarioService scenarios,PeanutYieldService yields,ScoutAgent scout,
                          AgronomistAgent agronomist,OperationsAgent operations,EconomistAgent economist,
                          CoordinatorAgent coordinator,KnowledgeModelClient model,AgentRepository repo) {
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
        long start = System.nanoTime();
        long id = session.fieldId();
        var mode = session.strategyMode();
        var scene = scenarios.status();
        emit.accept("stage",Map.of("sessionId",session.id(),"scenarioKey",scene.code(),"message","正在核对地块和沙盘数据"));
        var field = fields.get(id);
        var stage = Objects.toString(field.currentGrowthStage(),"未定生育期");
        var intent = model.parseAgentIntent(Map.of("message",chat.message(),"field_name",field.name(),"growth_stage",stage));
        var intentKey = intent.required("intent").textValue();
        var budgetNode = intent.required("budget_yuan_per_mu");
        var budget = budgetNode.isNull() ? null : budgetNode.decimalValue();
        var base = yields.evaluate(id);
        var observations = scout.read(id,base);
        boolean heavy = intent.required("mentions_heavy_irrigation").asBoolean() || chat.message().contains("强行灌溉");
        boolean irrigation = "IRRIGATION_PLAN".equals(intentKey)
                || intent.path("requested_action").asText().matches(".*(浇水|灌溉|补水|滴灌|漫灌|浇透|灌水).*");
        var agro = agronomist.read(field,chat.message(),heavy,irrigation,observations.data(),base);
        var devices = operations.devices(id);
        var money = economist.compare(base,observations.data(),agro,mode,budget,
                budget != null || "BUDGET_COMPARE".equals(intentKey) || scene.active() || "high".equals(agro.radar().aflatoxin().level()),
                field.areaMu() != null && field.areaMu().signum() > 0);
        var ops = operations.preview(field,mode,money.whatIf().recommended(),devices,observations.data().sprayWindow());
        var steps = List.of(observations.step(),agro.step(),ops.step(),money.step());
        var conflicts = coordinator.arbitrate(observations.data(),agro,money,budget,mode);
        var trace = Map.of("expertSteps",steps,"conflicts",conflicts,"safetyVeto",agro.safety().blocked(),
                "level",agro.safety().level(),"safety",agro.safety(),
                "scenario",scene,"intent",intent,"ragPassages",agro.passages(),"proposedActionPreview",ops.proposedActionPreview());
        var comparison = Map.of("whatIf",money.whatIf(),"options",money.options());
        emit.accept("trace",trace);
        emit.accept("what_if",comparison);
        emit.accept("sources",agro.passages());
        var evidence = new LinkedHashMap<String,Object>();
        evidence.put("message",chat.message());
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
        long turn = repo.save(chat,session,owner,scene.code(),intentKey,replay,comparison,done,(int)((System.nanoTime()-start)/1_000_000));
        ObjectNode result = done.deepCopy();
        result.put("sessionId",session.id().toString()).put("turnId",turn);
        emit.accept("done",result);
    }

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
