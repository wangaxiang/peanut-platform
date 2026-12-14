package com.peanut.module.agent;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.*;
import com.peanut.module.knowledge.KnowledgeModelClient;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

class AgriAgentOrchestratorTest {
    @Test
    void viewerCannotApproveOrRejectEvenOnAuthorizedField() throws Exception {
        var service=new AgentActionService(null,null,null,null,null,null);
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new AgentController(null,null,null,service)).build();
        var viewer=new AuthService.User(2,"viewer","VIEWER",List.of(6L));
        for (String path:List.of("approve","reject")) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .post("/api/agent/actions/7/"+path)
                    .requestAttr(com.peanut.module.auth.AuthHttp.class.getName()+".user",viewer))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        }
    }

    @Test
    void viewerChatDoesNotCreateSharedApprovalCards() {
        var json=new ObjectMapper();
        var repo=mock(AgentRepository.class);
        var fields=mock(FieldService.class);
        var field=mock(FieldVO.class);
        when(fields.get(6L)).thenReturn(field);
        when(field.name()).thenReturn("东田");
        var scenarios=mock(DemoScenarioService.class);
        when(scenarios.status()).thenReturn(new DemoScenarioService.Status(false,"live","实况","",null,List.of()));
        var model=mock(KnowledgeModelClient.class);
        when(model.parseAgentIntent(anyMap())).thenReturn(json.createObjectNode().put("intent","FARM_LOG"));
        var parsed=json.createObjectNode();
        parsed.putArray("events").addObject().put("eventType","DRAIN");
        when(model.parseAgentEvents(any())).thenReturn(parsed);
        var proposals=mock(AgentProposals.class);
        var agent=new AgriAgentOrchestrator(fields,scenarios,null,null,null,null,null,null,model,repo,proposals,
                java.time.Clock.systemUTC(),null,null);
        var chat=new AgriAgentOrchestrator.Chat(6,null,"今天清沟了",null);
        var viewer=new AuthService.User(2,"viewer","VIEWER",List.of(6L));
        var session=agent.prepare(chat,viewer);
        var output=new HashMap<String,Object>();
        agent.streamForUser(chat,session,viewer,output::put,viewer.fieldIds());
        assertThat(output.get("actions")).isEqualTo(List.of());
        assertThat(output.get("delta").toString()).contains("仅供核对");
        verify(proposals,never()).batch(anyLong(),any());
        verify(repo).save(eq(chat),eq(session),eq(viewer.id()),eq("live"),eq("FARM_LOG"),
                any(),isNull(),any(),anyInt(),eq(List.of()),isNull());
    }

    private static EconomistAgent.Option option(String action,String cost,String saved,String roi,boolean feasible) {
        var amount = new BigDecimal(cost);
        return new EconomistAgent.Option(action,action,BigDecimal.ONE,null,null,new BigDecimal(saved),amount,
                new BigDecimal(roi),feasible,amount.compareTo(BigDecimal.valueOf(60)) <= 0,"",false);
    }

    @ParameterizedTest
    @CsvSource({"BALANCED,SPRAY_AND_GROWTH_CONTROL","COST_SAVER,IRRIGATION_AND_CALCIUM","ECO_GREEN,IRRIGATION_AND_CALCIUM"})
    void ranksOnlyFeasibleOptionsWithinSixtyYuan(AgentStrategyMode mode,String expected) {
        var options = List.of(option("OBSERVE","0","0","0",true),
                option("IRRIGATION_AND_CALCIUM","12","45","3.75",true),
                option("SPRAY_AND_GROWTH_CONTROL","45","180","4",true),
                option("over-budget","61","900","14.75",true),option("vetoed","1","500","500",false));
        assertThat(EconomistAgent.choose(options,mode).action()).isEqualTo(expected);
    }
    @ParameterizedTest
    @CsvSource({"44.99,3.5,OBSERVE","45,3.49,OBSERVE","45,3.5,DRIP"})
    void costSaverRequiresBothThresholds(String gain,String roi,String selected) {
        assertThat(EconomistAgent.choose(List.of(option("OBSERVE","0","0","0",true),option("DRIP","12",gain,roi,true)),
                AgentStrategyMode.COST_SAVER).action()).isEqualTo(selected);
    }
    @Test
    void rejectsWrongFieldBeforeSubmittingWork() {
        var repo = mock(AgentRepository.class);
        var agent = new AgriAgentOrchestrator(null,null,null,null,null,null,null,null,null,repo,null,null,null,null);
        var chat = new AgriAgentOrchestrator.Chat(9,UUID.randomUUID(),"查看",null);
        var user = new AuthService.User(3,"viewer","VIEWER",List.of(5L));
        assertThatThrownBy(() -> agent.prepare(chat,user)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(repo);
        when(repo.access(chat.sessionId(),null)).thenReturn(new AgentRepository.Session(chat.sessionId(),5,AgentStrategyMode.BALANCED));
        assertThatThrownBy(() -> agent.prepare(chat,null)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void rejectsTruncatedOrMixedProviderAnswersBeforeSaving() {
        var json = new ObjectMapper();
        var events = new AgriAgentOrchestrator.AnswerEvents((name,data) -> {});
        var delta = json.createObjectNode().put("text","结论");
        assertThatIllegalStateException().isThrownBy(() -> events.accept("delta",delta));
        var meta = json.createObjectNode().put("provider","ollama").put("model","local");
        events.accept("meta",meta);
        events.accept("delta",delta);
        var done = meta.deepCopy().put("answer","其他结论").put("grounded",true);
        done.putArray("sources");
        assertThatIllegalStateException().isThrownBy(() -> events.verify(done));
        done.put("answer","结论").put("provider","openai_compat");
        assertThatIllegalStateException().isThrownBy(() -> events.verify(done));
    }

    @ParameterizedTest
    @CsvSource({"true,,1","true,25,0.5","false,,1"})
    void comparesFullAndStagedCoverageWithUnknownForecast(boolean dry, BigDecimal budget, BigDecimal coverage) {
        var yields = mock(PeanutYieldService.class);
        var base = mock(PeanutYieldEngine.Evaluation.class, RETURNS_DEEP_STUBS);
        when(base.sevenDayOutlook().idleYieldKgPerMu()).thenReturn(BigDecimal.valueOf(200));
        when(base.sevenDayOutlook().avoidableLossYuanPerMu()).thenReturn(BigDecimal.valueOf(336));
        when(base.qualityPricing().effectivePriceYuanPerKg()).thenReturn(BigDecimal.valueOf(4));
        when(base.estimatedYieldKgPerMu()).thenReturn(BigDecimal.valueOf(284));
        when(yields.simulate(anyLong(),any())).thenReturn(base);
        var scout = mock(ScoutAgent.Reading.class, RETURNS_DEEP_STUBS);
        when(scout.dry(null)).thenReturn(dry);
        when(scout.sprayWindow().status()).thenReturn("unknown");
        when(scout.untreatedPests()).thenReturn(1L);
        var agro = mock(AgronomistAgent.Report.class, RETURNS_DEEP_STUBS);
        var result = new EconomistAgent(yields).compare(base,scout,agro,
                dry ? AgentStrategyMode.COST_SAVER : AgentStrategyMode.BALANCED,budget,true,true);
        var best = result.whatIf().recommended();
        assertThat(best.action()).isEqualTo(dry ? "IRRIGATION_AND_CALCIUM" : "SPRAY_AND_GROWTH_CONTROL");
        assertThat(best.coverage()).isEqualByComparingTo(coverage);
        if (!dry) assertThat(best.condition()).contains("现场核对风速");
        if (!dry) {
            when(scout.sprayWindow().status()).thenReturn("avoid");
            var rain = new EconomistAgent(yields).compare(base,scout,agro,AgentStrategyMode.BALANCED,null,false,true);
            assertThat(rain.whatIf().recommended().action()).isEqualTo("OBSERVE");
            assertThat(rain.whatIf().recommended().condition()).contains("1 条待处理病虫害","不宜施药");
        }
    }

    @ParameterizedTest
    @CsvSource({"block,true","warn,false"})
    void ordinaryIrrigationRespectsHardGuardsOnly(String level, boolean blocked) {
        var radar = mock(PeanutAgronomyRadar.class, RETURNS_DEEP_STUBS);
        var field = mock(FieldVO.class);
        var guard = mock(com.peanut.module.irrigation.IrrigationAgronomyGuard.class);
        when(guard.evaluate(anyLong(),any())).thenReturn(List.of(
                new com.peanut.module.irrigation.IrrigationAgronomyGuard.Guardrail(level,"rain_skip","限制灌水")));
        var model = mock(KnowledgeModelClient.class);
        when(model.search(anyString(),anyString(),anyString())).thenReturn(new KnowledgeModelClient.SearchHits(List.of(),0.46));
        var report = new AgronomistAgent(radar,guard,model).read(field,"滴灌",false,true,
                mock(ScoutAgent.Reading.class),mock(PeanutYieldEngine.Evaluation.class, RETURNS_DEEP_STUBS));
        assertThat(report.safety().blocked()).isEqualTo(blocked);
        assertThat(report.step().role()).isEqualTo(blocked ? "安全否决" : "农艺研判");
    }

    @Test
    void confirmationMetadataDoesNotChangeDecision() {
        var before = new ObjectMapper().createObjectNode().put("acknowledgeWarnings",false)
                .put("waterM3PerMu",1).put("durationMin",120);
        var confirmed = before.deepCopy().put("acknowledgeWarnings",true).put("waterM3PerMu",1.0);
        assertThat(AgentActionService.decision(before,confirmed)).isEqualTo("APPROVED");
        assertThat(confirmed.get("acknowledgeWarnings").asBoolean()).isTrue();
        assertThat(before.get("acknowledgeWarnings").asBoolean()).isFalse();
        assertThat(AgentActionService.decision(before,confirmed.deepCopy().put("waterM3PerMu",2))).isEqualTo("MODIFIED_APPROVED");
        assertThat(AgentActionService.decision(before,confirmed.deepCopy().put("durationMin",90))).isEqualTo("MODIFIED_APPROVED");
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void visionKeepsDiagnosisEvidenceAndOnlyDraftsForCurrentPhoto(boolean detected) {
        var json=new ObjectMapper();
        var vision=json.createObjectNode().put("severity",detected?"low":"none");
        vision.putArray("intervals").add("近期使用吡唑醚菌酯");
        var boxes=json.createArrayNode();
        if (detected) {
            boxes.addObject().put("name","锈病").put("confidence",0.35);
            boxes.addObject().put("name","叶斑病").put("confidence",0.87);
        }
        AgentVisionController.describe(vision,boxes);
        var fields=mock(FieldService.class,RETURNS_DEEP_STUBS);
        when(fields.get(6L).name()).thenReturn("东区3号田");
        when(fields.get(6L).id()).thenReturn(6L);
        var scenes=mock(DemoScenarioService.class,RETURNS_DEEP_STUBS);
        when(scenes.status().code()).thenReturn("live");
        var model=mock(KnowledgeModelClient.class);
        when(model.parseAgentIntent(anyMap())).thenReturn(json.createObjectNode().putNull("budget_yuan_per_mu")
                .put("mentions_heavy_irrigation",false));
        var hit=new KnowledgeModelClient.Hit(21,"植保手册","复核症状",0.9,1L,true);
        var agro=mock(AgronomistAgent.class,RETURNS_DEEP_STUBS);
        var report=agro.read(any(),any(),anyBoolean(),anyBoolean(),any(),any());
        when(report.safety().level()).thenReturn("PASS");
        when(report.passages()).thenReturn(List.of(hit));
        var db=mock(org.springframework.jdbc.core.simple.JdbcClient.class,RETURNS_DEEP_STUBS);
        when(db.sql(anyString()).param(eq("f"),eq(6L)).query(Integer.class).optional()).thenReturn(Optional.of(350));
        when(db.sql(anyString()).query(Long.class).single()).thenReturn(11L);
        var prescriptions=mock(com.peanut.module.prescription.PrescriptionService.class);
        var proposals=new AgentProposals(db,json,prescriptions,mock(FieldMemoryService.class));
        var repo=mock(AgentRepository.class);
        var agent=new AgriAgentOrchestrator(fields,scenes,mock(PeanutYieldService.class,RETURNS_DEEP_STUBS),
                mock(ScoutAgent.class,RETURNS_DEEP_STUBS),agro,mock(OperationsAgent.class,RETURNS_DEEP_STUBS),
                mock(EconomistAgent.class,RETURNS_DEEP_STUBS),mock(CoordinatorAgent.class),model,repo,proposals,java.time.Clock.systemUTC(),null,mock(FieldMemoryService.class));
        when(model.synthesizeAgent(any(),any())).thenAnswer(call -> {
            Map<String,Object> evidence=call.getArgument(0);
            assertThat(evidence).containsKeys("whatIf","options","vision","ragPassages");
            assertThat(((JsonNode)evidence.get("vision")).has("detections")).isFalse();
            BiConsumer<String,JsonNode> send=call.getArgument(1);
            var done=json.createObjectNode().put("provider","ollama").put("model","local");
            send.accept("meta",done.deepCopy());
            send.accept("delta",json.createObjectNode().put("text","复核症状【资料1】"));
            done.put("answer","复核症状【资料1】").put("grounded",true).putArray("sources").addPOJO(hit);
            return done;
        });
        var chat=new AgriAgentOrchestrator.Chat(6,null,"诊断",null);
        var events=new HashMap<String,Object>();
        agent.consult(chat,agent.prepare(chat,null),null,events::put,vision,System.nanoTime());
        verify(agro).read(any(),contains(detected?"叶斑病":"未检出"),anyBoolean(),anyBoolean(),any(),any());
        var trace=(Map<?,?>)events.get("trace");
        assertThat((List<?>)trace.get("expertSteps")).hasSize(4);
        assertThat(trace.get("ragPassages")).isEqualTo(List.of(hit));
        assertThat(trace.get("conflicts").toString()).contains("吡唑醚菌酯","轮换");
        assertThat(((JsonNode)events.get("done")).get("answer").asText()).contains("【资料1】");
        var cards=(List<?>)events.get("actions");
        verifyNoInteractions(prescriptions);
        if (!detected) assertThat(cards).isEmpty();
        else {
            var payload=((AgentProposals.Card)cards.getFirst()).proposedPayload();
            assertThat(payload.path("targetPestCode").asText()).isEqualTo("leaf_spot");
            assertThat(payload.path("title").asText()).contains("叶斑病");
        }
    }

    @Test
    void passesUndeterminedStageToBothModelRequests() {
        var fields = mock(FieldService.class, RETURNS_DEEP_STUBS);
        when(fields.get(6L).name()).thenReturn("新地块");
        var scenes = mock(DemoScenarioService.class, RETURNS_DEEP_STUBS);
        when(scenes.status().code()).thenReturn("live");
        var model = mock(KnowledgeModelClient.class);
        when(model.parseAgentIntent(anyMap())).thenReturn(new ObjectMapper().createObjectNode()
                .put("intent","FIELD_ADVICE").putNull("budget_yuan_per_mu").put("mentions_heavy_irrigation",false));
        var agro = mock(AgronomistAgent.class, RETURNS_DEEP_STUBS);
        when(agro.read(any(),any(),anyBoolean(),anyBoolean(),any(),any()).safety().level()).thenReturn("PASS");
        var agent = new AgriAgentOrchestrator(fields,scenes,mock(PeanutYieldService.class, RETURNS_DEEP_STUBS),
                mock(ScoutAgent.class, RETURNS_DEEP_STUBS),agro,mock(OperationsAgent.class, RETURNS_DEEP_STUBS),
                mock(EconomistAgent.class, RETURNS_DEEP_STUBS),mock(CoordinatorAgent.class),model,mock(AgentRepository.class),
                mock(AgentProposals.class),java.time.Clock.systemUTC(),null,mock(FieldMemoryService.class));
        var chat = new AgriAgentOrchestrator.Chat(6,null,"巡田",null);
        var stop = new IllegalStateException("证据已发送");
        when(model.synthesizeAgent(anyMap(),any())).thenThrow(stop);
        assertThatThrownBy(() -> agent.stream(chat,agent.prepare(chat,null),null,(k,v) -> {})).isSameAs(stop);
        verify(model).parseAgentIntent(argThat(m -> "未定生育期".equals(m.get("growth_stage"))));
        verify(model).synthesizeAgent(argThat((Map<?,?> m) -> "未定生育期".equals(((Map<?,?>)m.get("fieldProfile")).get("growthStage"))),any());
    }

    @Nested
    @EnabledIfEnvironmentVariable(named="PEANUT_TEST_POSTGIS", matches="true")
    @SpringBootTest(properties={"weather.open-meteo-url=http://127.0.0.1:1","jwt.secret="})
    @Transactional
    class WithPostgis {
        @Autowired AgriAgentOrchestrator agent;
        @Autowired AgentRepository repo;
        @Autowired AgentActionService actions;
        @Autowired FieldEconomicsService economics;
        @Autowired JdbcTemplate db;
        @Autowired DemoScenarioService scenarios;
        @Autowired ObjectMapper json;
        @MockBean KnowledgeModelClient ai;
        long field;
        JsonNode evidence;

        @BeforeEach
        void setup() {
            field = db.queryForObject("""
                    INSERT INTO field(name,area_mu,geometry,sow_date) VALUES ('测试田',20,
                    ST_MakeEnvelope(116,34,116.01,34.01,4326),current_date-45) RETURNING id
                    """,Long.class);
            db.update("INSERT INTO irrigation_device(field_id,device_sn,online) VALUES (?,?,true)",field,UUID.randomUUID().toString());
            when(ai.parseAgentIntent(anyMap())).thenReturn(json.createObjectNode().put("intent","BUDGET_COMPARE")
                    .put("budget_yuan_per_mu",60).put("mentions_heavy_irrigation",true));
            when(ai.search(anyString(),anyString(),anyString())).thenReturn(new KnowledgeModelClient.SearchHits(
                    List.of(new KnowledgeModelClient.Hit(1,"花生手册","巡田复核",0.9,null,true)),0.46));
            when(ai.synthesizeAgent(any(),any())).thenAnswer(call -> {
                evidence=json.valueToTree(call.getArgument(0,Object.class));
                BiConsumer<String,JsonNode> emit=call.getArgument(1);
                emit.accept("meta",json.createObjectNode().put("provider","deterministic").put("model","template"));
                emit.accept("delta",json.createObjectNode().put("text","复核"));
                var done=json.createObjectNode().put("answer","复核").put("provider","deterministic").put("model","template");
                done.put("grounded",true).putArray("sources"); return done;
            });
        }
        AgentRepository.Session run(DemoScenarioService.Scenario scenario, UUID previous) {
            var chat=new AgriAgentOrchestrator.Chat(field,previous,"预算 60 元/亩，立刻大水浇透",AgentStrategyMode.BALANCED);
            var session=agent.prepare(chat,null);
            var events=new ArrayList<String>();
            scenarios.with(scenario,() -> {
                agent.stream(chat,session,null,(name,data) -> events.add(name));
                return null;
            });
            assertThat(events).containsExactly("stage","trace","what_if","actions","spatial","sources","meta","delta","done");
            return session;
        }
        @Test
        void logsBatchAndReplaysModifiedDecisionAndSpatialDirective() {
            var today=java.time.LocalDate.now(Agronomy.ZONE);
            when(ai.parseAgentIntent(anyMap())).thenReturn(json.createObjectNode().put("intent","FARM_LOG")
                    .put("requestedLayer","pest").put("spatialRequested",true));
            var parsed=json.createObjectNode().put("isFarmLog",true);
            var events=parsed.putArray("events");
            events.addObject().put("eventType","SPRAY").put("eventDate",today.toString()).put("dosageText","2 桶")
                    .put("productName","吡唑醚菌酯").put("safetyIntervalDays",14).put("totalCostYuan",180);
            events.addObject().put("eventType","DRAIN").put("eventDate",today.toString()).put("remark","清沟");
            when(ai.parseAgentEvents(any())).thenReturn(parsed);
            var session=run(DemoScenarioService.Scenario.LIVE,null);
            var turn=repo.turns(session.id(),null).getFirst();
            assertThat(turn.at("/spatialDirective/switchLayer").asText()).isEqualTo("pest");
            var card=turn.at("/actions/0");
            long id=card.required("id").longValue();
            var request=new org.springframework.mock.web.MockHttpServletRequest();
            var payload=card.required("proposedPayload").deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode)payload.at("/events/0")).put("totalCostYuan",168);
            var result=actions.approve(id,payload,request);
            assertThat(result.path("status").asText()).isEqualTo("EXECUTED");
            assertThat(result.path("decision").asText()).isEqualTo("MODIFIED_APPROVED");
            assertThat(result.path("entityIds").size()).isEqualTo(2);
            assertThat(db.queryForList("SELECT event_type FROM farm_event WHERE field_id=? ORDER BY id",String.class,field))
                    .containsExactly("spray","drain");
            assertThat(economics.read(field,null,125).totals().pesticideCostYuan()).isEqualByComparingTo("168");
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM agent_field_memory WHERE field_id=? AND active AND source='AUTO_EVENT'
                    AND memory_type='PESTICIDE_INTERVAL' AND (expires_at AT TIME ZONE 'Asia/Shanghai')::date=?
                    """,Integer.class,field,today.plusDays(14))).isOne();
            assertThat(repo.turns(session.id(),null).getFirst().at("/actions/0/receipt/decision").asText())
                    .isEqualTo("MODIFIED_APPROVED");
            assertThatThrownBy(()->actions.approve(id,null,request)).isInstanceOf(ResponseStatusException.class);
        }

        @Test
        void vetoCannotDispatchAndAlternativeCanBeRejected() {
            var session=run(DemoScenarioService.Scenario.HARVEST,null);
            var cards=repo.turns(session.id(),null).getFirst().required("actions");
            assertThat(cards.size()).isEqualTo(2);
            var request=new org.springframework.mock.web.MockHttpServletRequest();
            assertThatThrownBy(()->actions.approve(cards.get(0).required("id").longValue(),null,request))
                    .isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(400));
            long id=cards.get(1).required("id").longValue();
            request.setAttribute(com.peanut.module.auth.AuthHttp.class.getName()+".user",
                    new AuthService.User(2,"operator","OPERATOR",List.of(field+1)));
            assertThatThrownBy(()->actions.reject(id,"越权",request))
                    .isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(403));
            var local=new org.springframework.mock.web.MockHttpServletRequest();
            assertThat(actions.reject(id,"暂缓",local).path("status").asText()).isEqualTo("REJECTED");
            assertThat(actions.list(field,local)).hasSize(2);
        }

        @Test
        void computesSolubleCalciumFromConfirmedPrescription() {
            db.update("""
                    INSERT INTO prescription_map(field_id,map_type,zones,summary,status)
                    VALUES (?,'fertilize','{}','{"total_area_mu":20,"total_cao_kg":5.20}','confirmed')
                    """,field);
            var chat = new AgriAgentOrchestrator.Chat(field,null,"比较方案",AgentStrategyMode.ECO_GREEN);
            var session = agent.prepare(chat,null);
            scenarios.with(DemoScenarioService.Scenario.FLOWERING,() -> {
                agent.stream(chat,session,null,(name,data) -> {});
                return null;
            });
            var plan = repo.turns(session.id(),null).getFirst().at("/trace/proposedActionPreview");
            assertThat(plan.get("totalWaterM3").decimalValue()).isEqualByComparingTo("300");
            assertThat(plan.get("calciumNitrateKg").decimalValue()).isEqualByComparingTo("20");
            assertThat(plan.get("solutionPct").decimalValue()).isPositive().isLessThanOrEqualTo(new BigDecimal("0.4"));
        }

        @Test
        void diagnosesFourSnapshotsAndReplaysOnlyLastThreeTurns() {
            UUID id=null;
            var losses=new HashSet<BigDecimal>();
            for (var scene : DemoScenarioService.Scenario.values()) {
                var session=run(scene,id);
                id=session.id();
                losses.add(evidence.at("/whatIf/atRiskYuanPerMu").decimalValue());
                assertThat(evidence.path("expertSteps").size()).isEqualTo(4);
                assertThat(evidence.at("/whatIf/recommended/withinBudget").booleanValue()).isTrue();
                assertThat(evidence.path("options").size()).isBetween(3,4);
                switch (scene) {
                    case LIVE -> assertThat(evidence.at("/scenario/code").asText()).isEqualTo("live");
                    case FLOWERING -> assertThat(evidence.at("/whatIf/recommended/action").asText()).isEqualTo("IRRIGATION_AND_CALCIUM");
                    case POD -> assertThat(evidence.path("conflicts").toString()).contains("控旺与禁喷窗口");
                    case HARVEST -> {
                        assertThat(evidence.at("/safetyVeto/level").asText()).isEqualTo("BLOCK");
                        var trace = repo.turns(id,null).getLast().path("trace");
                        assertThat(trace.path("safetyVeto").booleanValue()).isTrue();
                        assertThat(trace.path("level").asText()).isEqualTo("BLOCK");
                        assertThat(evidence.at("/safetyVeto/sevenDayAvoidableLossYuanPerMu").decimalValue()).isPositive();
                        assertThat(evidence.at("/whatIf/recommended/action").asText()).isEqualTo("TIMELY_HARVEST");
                    }
                }
            }
            assertThat(losses).hasSize(4);
            run(DemoScenarioService.Scenario.LIVE,id);
            assertThat(evidence.path("history").size()).isEqualTo(3);
            assertThat(evidence.at("/history/0/scenarioKey").asText()).isEqualTo("flowering_drought");
            assertThat(repo.sessions(field,null)).hasSize(1);
            assertThat(repo.turns(id,null)).hasSize(5);
            var other=new AuthService.User(11,"reader","VIEWER",List.of(field));
            UUID privateSession=id;
            assertThatThrownBy(() -> repo.turns(privateSession,other)).isInstanceOf(ResponseStatusException.class);
        }
    }
}
