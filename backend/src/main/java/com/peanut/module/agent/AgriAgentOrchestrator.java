package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.*;
import com.peanut.module.knowledge.KnowledgeModelClient;
import com.peanut.module.patrol.PatrolService;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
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
    private final FieldWeather weather;
    private final PatrolService patrol;

    private static final Pattern HEAVY_IRRIGATION=Pattern.compile("大水浇透|大水漫灌|漫灌|狠狠浇|大水灌|满灌|强行灌溉");
    private static final Pattern COST_HINT=Pattern.compile("省点钱|省钱|省成本|控本|预算紧|性价比|精打细算|预算[^，。；]{0,16}[元块]");
    private static final Pattern ECO_HINT=Pattern.compile("少打药|绿色|生态|控氮|减药|低浓度");
    private static final Set<String> DIRECT_DRAFTS=Set.of("PATROL_MISSION","GROWTH_REPORT","DIRECT_PRESCRIPTION","DIRECT_IRRIGATION");

    AgriAgentOrchestrator(FieldService fields,DemoScenarioService scenarios,PeanutYieldService yields,ScoutAgent scout,
                          AgronomistAgent agronomist,OperationsAgent operations,EconomistAgent economist,
                          CoordinatorAgent coordinator,KnowledgeModelClient model,AgentRepository repo,
                          AgentProposals proposals,Clock clock,FleetSchedulerEngine fleet,FieldMemoryService memories,
                          FieldWeather weather,PatrolService patrol) {
        this.weather=weather; this.patrol=patrol;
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
        return new AgentRepository.Session(previous == null ? UUID.randomUUID() : previous.id(), chat.fieldId(), chat.strategyMode());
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
        var scene = scenarios.status();
        emit.accept("stage",Map.of("sessionId",session.id(),"scenarioKey",scene.code(),"message","正在理解你的问题"));
        var field = fields.get(id);
        var stage = Objects.toString(field.currentGrowthStage(),"未定生育期");
        var history=chat.sessionId()==null?List.<JsonNode>of():repo.recent(session.id());
        var notes=memories==null?List.<String>of():memories.active(id);
        var planBody=new LinkedHashMap<String,Object>();
        planBody.put("message",chat.message()); planBody.put("field_name",field.name()); planBody.put("growth_stage",stage);
        planBody.put("variety",field.variety()); planBody.put("area_mu",field.areaMu()); planBody.put("soil_type",field.soilType());
        planBody.put("history",history); planBody.put("active_memories",notes.stream().limit(8).toList());
        planBody.put("scenario_code",scene.code());
        var intent = model.planAgentTurn(planBody);
        String question=chat.message();
        boolean heavy=intent.path("mentions_heavy_irrigation").asBoolean() || HEAVY_IRRIGATION.matcher(question).find();
        if (heavy && vision==null && !Set.of("FLEET_SCHEDULE","WATCHDOG_SETUP","FARM_LOG","BUDGET_COMPARE","IRRIGATION_PLAN","SAFETY_CHECK","DIRECT_IRRIGATION")
                .contains(intent.required("intent").asText())) {
            ObjectNode guarded=intent.deepCopy();
            intent=guarded.put("intent","IRRIGATION_PLAN").put("mentions_heavy_irrigation",true);
        }
        if (vision!=null) {
            question=(vision.hasNonNull("topPestName") ? "花生实拍检出"+vision.get("topPestName").asText()+"，防治与用药安全。"
                    : "花生叶片实拍未检出明确目标，如何复查？")+question;
            ObjectNode detected=intent.deepCopy();
            intent=detected.put("intent","PEST_CHECK").put("requestedLayer","pest").put("spatialRequested",true);
        }
        var intentKey = intent.required("intent").textValue();
        var preferred=resolveAutoStrategy(chat,intent,notes,stage,null,null);
        var selectedSession=new AgentRepository.Session(session.id(),id,preferred.mode());
        var today=LocalDate.now(clock.withZone(Agronomy.ZONE));
        var spatial=proposals.spatial(field,intent);
        boolean clarify=vision==null && !heavy && !"SAFETY_CHECK".equals(intentKey) && intent.path("needsClarification").asBoolean();
        if (vision==null && (clarify || DIRECT_DRAFTS.contains(intentKey))) {
            var trace=new LinkedHashMap<String,Object>();
            trace.put("scenario",scene); trace.put("intent",intent); trace.put("conflicts",List.of());
            trace.put("expertSteps",List.of()); trace.put("ragPassages",List.of()); trace.put("safetyVeto",false); trace.put("grounded",true);
            var evidence=new LinkedHashMap<String,Object>();
            evidence.put("message",question); evidence.put("fieldProfile",fieldProfile(id,field,stage));
            preferred.describe(trace,evidence);
            List<AgentProposals.Card> cards=List.of();
            if (clarify) {
                evidence.put("chatMode","clarify");
                evidence.put("clarificationQuestion",intent.path("clarificationQuestion").textValue());
            } else if (!readOnly || "DIRECT_IRRIGATION".equals(intentKey)) {
                evidence.put("chatMode","task_draft");
                var args=intent.path("toolArgs");
                switch (intentKey) {
                    case "PATROL_MISSION" -> cards=List.of(proposals.patrolMission(field,args.path("task_name").textValue(),
                            args.path("purpose").textValue(),weather==null?null:weather.daily(id,stage,null),
                            patrol==null?null:patrol.pickAvailableDroneId(id).orElse(null)));
                    case "GROWTH_REPORT" -> cards=List.of(proposals.growthReport(field,
                            parseDateOrDefault(args.path("report_date").textValue(),today),
                            args.path("title").textValue()));
                    case "DIRECT_PRESCRIPTION" -> {
                        boolean spray="spray".equals(args.path("map_type").asText(intent.path("map_type").textValue()));
                        var reading=spray?scout.read(id,yields.evaluate(id)).data():null;
                        cards=List.of(proposals.directPrescription(field,spray,args.path("title").textValue(),reading));
                    }
                    case "DIRECT_IRRIGATION" -> {
                        var base=yields.evaluate(id);
                        var reading=scout.read(id,base).data();
                        var agro=agronomist.read(field,null,heavy,true,reading,base);
                        trace.put("safetyVeto",agro.safety().blocked()); trace.put("safety",agro.safety());
                        evidence.put("safetyVeto",agro.safety());
                        var quota=args.path("water_m3_per_mu");
                        if (!quota.isNumber()) quota=intent.path("requested_water_m3_per_mu");
                        if (!readOnly) cards=proposals.directIrrigation(field,quota.isNumber()?quota.decimalValue():null,
                                args.path("mode").textValue(),agro,operations,scene.active(),today,preferred.mode(),reading);
                        if (!readOnly && cards.isEmpty()) trace.put("actionAdvisory",AgentProposals.LOW_FLOW_MESSAGE);
                    }
                    default -> throw new IllegalStateException("未知的任务草稿意图");
                }
                if (!cards.isEmpty() && !"VETOED_BLOCKED".equals(cards.getFirst().status())) {
                    var payload=cards.getFirst().proposedPayload();
                    var parameters=((ObjectNode)payload).deepCopy().without(List.of("fieldId","taskName","title","routeGeojson",
                            "warnings","requiresAcknowledgement","acknowledgeWarnings","advisory"));
                    evidence.put("taskDraft",Map.of("title",draftTitle(intentKey,payload),"parameters",parameters,
                            "warnings",payload.path("warnings").isArray()?payload.get("warnings"):List.of()));
                }
            } else {
                evidence.put("chatMode","task_draft");
            }
            if (!clarify && cards.isEmpty() && !Boolean.TRUE.equals(trace.get("safetyVeto"))) {
                evidence.put("draftNotice",readOnly?"当前会话仅有查看权限，无法起草共享审批卡。":AgentProposals.LOW_FLOW_MESSAGE);
            }
            return finishLightTurn(chat,selectedSession,owner,emit,start,scene.code(),intentKey,trace,evidence,cards,spatial,List.of());
        }
        boolean note="MEMORY_NOTE".equals(intentKey);
        if ("FLEET_SCHEDULE".equals(intentKey) || "WATCHDOG_SETUP".equals(intentKey) || note) {
            var trace=new LinkedHashMap<String,Object>();
            trace.put("scenario",scene); trace.put("intent",intent); trace.put("expertSteps",List.of());
            trace.put("ragPassages",List.of()); trace.put("grounded",true);
            preferred.describe(trace,null);
            emit.accept("trace",trace);
            List<AgentProposals.Card> cards;
            ObjectNode result;
            if ("FLEET_SCHEDULE".equals(intentKey)) {
                var scheduled=fleet.schedule(scope,limit(intent,"total_budget_yuan"),limit(intent,"max_pump_hours"),
                        preferred.mode(),heavy,scene.active(),today,!readOnly);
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
            long turn=repo.save(chat,selectedSession,owner,scene.code(),intentKey,trace,null,result,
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
            long turn=repo.save(chat,selectedSession,owner,scene.code(),intentKey,trace,null,result,
                    (int)((System.nanoTime()-start)/1_000_000),cards,spatial);
            emit.accept("done",result.put("sessionId",session.id().toString()).put("turnId",turn));
            return turn;
        }
        if (vision == null && ("GENERAL_CHAT".equals(intentKey) || "QUICK_STATUS".equals(intentKey) || "KNOWLEDGE_QA".equals(intentKey))) {
            var trace = new LinkedHashMap<String,Object>();
            trace.put("scenario",scene); trace.put("intent",intent); trace.put("safetyVeto",false);
            trace.put("conflicts",List.of());
            var evidence = new LinkedHashMap<String,Object>();
            evidence.put("message",question);
            evidence.put("fieldProfile",fieldProfile(id,field,stage));
            evidence.put("scenario",scene);
            evidence.put("history",history);
            preferred.describe(trace,evidence);
            List<KnowledgeModelClient.Hit> sources = List.of();
            if ("GENERAL_CHAT".equals(intentKey)) {
                trace.put("expertSteps",List.of());
                trace.put("ragPassages",List.of());
                trace.put("grounded",true);
                evidence.put("chatMode","general_chat");
            } else if ("QUICK_STATUS".equals(intentKey)) {
                var base = yields.evaluate(id);
                var observations = scout.read(id,base);
                if (!notes.isEmpty()) {
                    String summary = String.join("；",notes);
                    int length = Math.min(160,summary.codePointCount(0,summary.length()));
                    evidence.put("activeMemories",summary.substring(0,summary.offsetByCodePoints(0,length)));
                }
                var quickStatus = new LinkedHashMap<String,Object>();
                quickStatus.put("moistureAssessment",moistureAssessment(stage,observations.data()));
                if (observations.data().soil() != null && observations.data().soil().soilTempC() != null) {
                    quickStatus.put("soilTempC",Math.round(observations.data().soil().soilTempC() * 10.0) / 10.0);
                }
                if (observations.data().air() != null) {
                    quickStatus.put("airTempC",Math.round(observations.data().air().value() * 10.0) / 10.0);
                    if (observations.data().air().condition() != null) {
                        quickStatus.put("weatherCondition",observations.data().air().condition());
                    }
                }
                if (observations.data().rainProbability48hPct() != null) {
                    quickStatus.put("rainProbability48hPct",Math.round(observations.data().rainProbability48hPct()));
                }
                quickStatus.put("untreatedPests",observations.data().untreatedPests());
                quickStatus.put("healthScore",base.healthScore());
                quickStatus.put("healthLabel",base.healthLabel());
                quickStatus.put("estimatedYieldKgPerMu",base.estimatedYieldKgPerMu());
                trace.put("expertSteps",List.of(observations.step()));
                trace.put("ragPassages",List.of());
                trace.put("grounded",true);
                evidence.put("chatMode","quick_status");
                evidence.put("quickStatus",quickStatus);
            } else {
                try {
                    boolean namesVariety = question.matches(".*[\\u4e00-\\u9fff]{2}\\d{1,5}号.*");
                    String variety = !namesVariety && field.variety() != null ? field.variety().trim() : "";
                    String query=intent.at("/toolArgs/search_query").asText(question);
                    String searchQuery = query.contains("花生") || namesVariety ? query : "花生 " + query;
                    var found = model.search(searchQuery,variety,"");
                    sources = found == null || found.hits() == null ? List.of()
                            : found.hits().stream().filter(KnowledgeModelClient.Hit::passedThreshold).toList();
                } catch (org.springframework.web.server.ResponseStatusException unavailable) {
                    if (!unavailable.getStatusCode().is5xxServerError()) throw unavailable;
                    sources = List.of();
                }
                trace.put("expertSteps",List.of());
                trace.put("ragPassages",sources);
                trace.put("grounded",!sources.isEmpty());
                evidence.put("chatMode","knowledge_qa");
                evidence.put("ragPassages",sources);
            }
            return finishLightTurn(chat,selectedSession,owner,emit,start,scene.code(),intentKey,trace,evidence,List.of(),spatial,sources);
        }
        var budget=limit(intent,"budget_yuan_per_mu");
        var base = yields.evaluate(id);
        var observations = scout.read(id,base);
        boolean irrigation = heavy || "IRRIGATION_PLAN".equals(intentKey)
                || intent.path("requested_action").asText().matches(".*(浇水|灌溉|补水|滴灌|漫灌|浇透|灌水).*");
        var agro = agronomist.read(field,question,heavy,irrigation,observations.data(),base);
        var strategy=resolveAutoStrategy(chat,intent,notes,stage,observations.data(),agro);
        var mode=strategy.mode();
        selectedSession=new AgentRepository.Session(session.id(),id,mode);
        var devices = operations.devices(id);
        var money = economist.compare(base,observations.data(),agro,mode,budget,
                vision != null || budget != null || "BUDGET_COMPARE".equals(intentKey) || scene.active() || "high".equals(agro.radar().aflatoxin().level()),
                field.areaMu() != null && field.areaMu().signum() > 0);
        var ops = operations.preview(field,mode,money.whatIf().recommended(),devices,observations.data().sprayWindow());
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
        strategy.describe(trace,null);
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
        evidence.put("fieldProfile",fieldProfile(id,field,stage));
        evidence.put("moistureAssessment",moistureAssessment(stage,observations.data()));
        evidence.put("scenario",scene); evidence.put("strategyMode",mode); evidence.put("expertSteps",steps);
        evidence.put("conflicts",conflicts); evidence.put("safetyVeto",agro.safety()); evidence.putAll(comparison);
        evidence.put("ragPassages",agro.passages()); evidence.put("history",history);
        strategy.describe(evidence,null);
        var received = new AnswerEvents(emit);
        JsonNode done = model.synthesizeAgent(evidence,received::accept);
        received.verify(done);
        var replay = new LinkedHashMap<String,Object>(trace);
        replay.put("meta",received.meta);
        replay.put("grounded",done.required("grounded").booleanValue());
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        long turn = repo.save(chat,selectedSession,owner,scene.code(),intentKey,replay,comparison,done,(int)((System.nanoTime()-start)/1_000_000),cards,spatial);
        ObjectNode result = done.deepCopy();
        result.put("sessionId",session.id().toString()).put("turnId",turn);
        emit.accept("done",result);
        return turn;
    }

    private long finishLightTurn(Chat chat,AgentRepository.Session session,Long owner,BiConsumer<String,Object> emit,
                                 long start,String scenario,String intent,Map<String,Object> trace,Map<String,Object> evidence,
                                 List<AgentProposals.Card> cards,AgentProposals.Spatial spatial,List<KnowledgeModelClient.Hit> sources) {
        emit.accept("trace",trace);
        emit.accept("what_if",NullNode.instance);
        emit.accept("actions",cards);
        emit.accept("spatial",spatial);
        emit.accept("sources",sources);
        var received=new AnswerEvents(emit);
        JsonNode done;
        if (evidence.get("draftNotice") instanceof String notice) {
            var local=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("provider","deterministic").put("model","template").put("fallbackUsed",false);
            received.accept("meta",local.deepCopy());
            received.accept("delta",com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("text",notice));
            local.put("answer",notice).put("grounded",true).putArray("sources");
            done=local;
        } else done=model.synthesizeAgent(evidence,received::accept);
        received.verify(done);
        trace.put("meta",received.meta);
        trace.put("grounded",done.required("grounded").booleanValue());
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        long turn=repo.save(chat,session,owner,scenario,intent,trace,null,done,
                (int)((System.nanoTime()-start)/1_000_000),cards,spatial);
        ObjectNode result=done.deepCopy();
        emit.accept("done",result.put("sessionId",session.id().toString()).put("turnId",turn));
        return turn;
    }

    private static LocalDate parseDateOrDefault(String value,LocalDate fallback) {
        if (value==null || value.isBlank()) return fallback;
        try {
            return LocalDate.parse(value.strip());
        } catch (java.time.format.DateTimeParseException invalid) {
            return fallback;
        }
    }

    private static String draftTitle(String intent,JsonNode payload) {
        return switch (intent) {
            case "PATROL_MISSION" -> payload.required("taskName").textValue();
            case "DIRECT_IRRIGATION" -> "fertigation".equals(payload.required("mode").textValue())?"水肥同施":"灌溉";
            default -> payload.required("title").textValue();
        };
    }

    record Strategy(AgentStrategyMode mode,String reason) {
        void describe(Map<String,Object> trace,Map<String,Object> evidence) {
            trace.put("strategyMode",mode);
            if (reason!=null) trace.put("autoStrategyReason",reason);
            if (evidence!=null) describe(evidence,null);
        }
    }

    static Strategy resolveAutoStrategy(Chat chat,JsonNode plan,List<String> notes,String stage,
                                        ScoutAgent.Reading reading,AgronomistAgent.Report agro) {
        if (chat.strategyMode()!=null) return new Strategy(chat.strategyMode(),null);
        String hint=plan.path("autoStrategy").asText(plan.path("auto_strategy").asText());
        if ("COST_SAVER".equals(hint) || COST_HINT.matcher(chat.message()).find() || plan.path("budget_yuan_per_mu").isNumber())
            return new Strategy(AgentStrategyMode.COST_SAVER,"按你本轮的控本要求，优先比较低投入方案。");
        if ("ECO_GREEN".equals(hint) || ECO_HINT.matcher(chat.message()).find())
            return new Strategy(AgentStrategyMode.ECO_GREEN,"按你本轮的绿色管理要求，优先评估控氮和减药措施。");
        for (String note:notes) {
            if (ECO_HINT.matcher(note).find()) return new Strategy(AgentStrategyMode.ECO_GREEN,"按地块已记录的绿色管理偏好评估。");
            if (COST_HINT.matcher(note).find() || note.matches(".*(节水|少浇|下调.*(灌水|定额)|(灌水|定额).*下调).*"))
                return new Strategy(AgentStrategyMode.COST_SAVER,"按地块已记录的节水控本偏好评估。");
        }
        if (reading==null || agro==null) return new Strategy(AgentStrategyMode.BALANCED,null);
        if (agro.safety().blocked() || agro.holdIrrigation() || reading.untreatedPests()>0
                || "high".equals(agro.radar().aflatoxin().level()))
            return new Strategy(AgentStrategyMode.BALANCED,"当前有需优先处置的农情风险，先按保产止损评估。");
        if (reading.soil()==null || reading.soil().relativeFcPct()==null || !reading.trustedSoil())
            return new Strategy(AgentStrategyMode.BALANCED,"墒情实测仍需复核，先按稳健保产原则评估。");
        if (reading.dry(stage)) return new Strategy(AgentStrategyMode.BALANCED,"实测墒情偏干，先按保产止损评估。");
        return new Strategy(AgentStrategyMode.COST_SAVER,"当前农情平稳，优先比较常规投入的边际回报。");
    }

    private static Map<String,Object> fieldProfile(long id, FieldVO field, String stage) {
        var profile = new LinkedHashMap<String,Object>();
        profile.put("id",id);
        profile.put("name",field.name());
        profile.put("crop","花生");
        profile.put("growthStage",stage);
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

    private static String moistureAssessment(String stage, ScoutAgent.Reading reading) {
        if (reading == null || reading.soil() == null || reading.soil().relativeFcPct() == null) {
            return "墒情缺测，请以现场手握成团复核为准";
        }
        double fc = reading.soil().relativeFcPct();
        var range = Agronomy.moistureRange(stage);
        String verdict = fc < range.min() ? "偏干（低于适宜下限，不可说成适宜或偏湿）"
                : fc > range.max() ? "偏湿（高于适宜上限，不可说成符合适宜范围）"
                : "适宜（位于适宜区间内）";
        return String.format(Locale.ROOT,"%.1f%% FC（%s），%s适宜区间 %d–%d%% FC，判定：%s",
                fc,Objects.toString(reading.moistureLabel(),"观测"),stage,range.min(),range.max(),verdict);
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
