package com.peanut.module.agent;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.*;
import com.peanut.module.knowledge.GrowthReportService;
import com.peanut.module.knowledge.KnowledgeModelClient;
import com.peanut.module.patrol.PatrolService;
import com.peanut.module.patrol.PatrolTask;
import jakarta.validation.Validator;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

class AgriAgentOrchestratorTest {
    @Test
    void patrolDraftWarnsAboutWindAndApprovalCreatesMission() throws Exception {
        var json=new ObjectMapper();
        var field=draftField(json);
        var flight=new FieldWeather.FlightConditions(true,true,List.of("预报风速偏大，建议避开大风时段执行"));
        var forecast=new FieldWeather.Forecast(List.of(),List.of(),null,false,flight,null);
        var card=draftProposals(json).patrolMission(field,null,"查长势",forecast,17L);
        var payload=card.proposedPayload();
        assertThat(card.actionType()).isEqualTo("PATROL_MISSION");
        assertThat(card.status()).isEqualTo("PENDING");
        assertThat(payload.path("warnings").get(0).asText()).contains("大风");
        assertThat(payload.path("taskName").asText()).isEqualTo("东田 · 无人机长势巡检");
        var route=payload.at("/routeGeojson/features");
        assertThat(route.size()).isEqualTo(payload.path("waypointCount").asInt()).isEqualTo(5);
        assertThat(route.get(0)).isEqualTo(route.get(4));
        route.forEach(point->assertThat(point.at("/geometry/type").asText()).isEqualTo("Point"));
        var patrol=mock(PatrolService.class);
        var created=mock(PatrolTask.class);
        when(created.id()).thenReturn(83L);
        when(patrol.create(any())).thenReturn(created);
        var execution=new AgentExecution(null,null,null,null,json,mock(Validator.class),null,null,patrol,null,null);
        var link=execution.execute(json.valueToTree(card),payload,"operator",null);
        verify(patrol).create(new PatrolService.CreateTask(6L,payload.get("taskName").asText(),null,null,17L,null,false,
                payload.get("routeGeojson")));
        assertThat(link.type()).isEqualTo("PATROL_MISSION");
        assertThat(link.ids()).containsExactly(83L);
        assertThat(link.deepLink()).isEqualTo("#/patrol/missions?fieldId=6");
    }

    @Test
    void growthReportDraftApprovalGeneratesPdf() throws Exception {
        var json=new ObjectMapper();
        var date=LocalDate.of(2026,12,16);
        var card=draftProposals(json).growthReport(draftField(json),date,null);
        assertThat(card.status()).isEqualTo("PENDING");
        assertThat(card.proposedPayload().get("summaryHint").asText()).contains("近 7 天","PDF");
        var reports=mock(GrowthReportService.class);
        String url="/api/fields/6/growth-reports/2026-12-16/pdf";
        when(reports.generate(6,date)).thenReturn(new GrowthReportService.Report(6,date,url));
        var execution=new AgentExecution(null,null,null,null,json,null,null,null,null,reports,null);
        var link=execution.execute(json.valueToTree(card),card.proposedPayload(),"operator",null);
        verify(reports).generate(6,date);
        assertThat(link.type()).isEqualTo("GROWTH_REPORT");
        assertThat(link.ids()).containsExactly(6L);
        assertThat(link.deepLink()).isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void directIrrigationPreservesWarningsAndHardVeto(boolean blocked) throws Exception {
        var json=new ObjectMapper();
        var field=draftField(json);
        var reason=blocked?"当前气温 ≤ 0°C，暂停露地滴灌":"当前墒情偏湿，建议顺延灌溉";
        var safety=new AgronomistAgent.Safety(blocked,blocked?"BLOCK":"PASS",List.of(reason),"先清沟排水",null,null);
        var report=new AgronomistAgent.Report(null,safety,true,List.of(),null);
        var cards=draftProposals(json).directIrrigation(field,BigDecimal.TEN,"滴灌",report,null,false,LocalDate.of(2026,12,16));
        if (blocked) {
            assertThat(cards).extracting(AgentProposals.Card::actionType).containsExactly("VETOED_BLOCKED","FARM_EVENT_BATCH");
            assertThat(cards.getFirst().vetoReason()).contains("暂停露地滴灌");
            assertThat(cards.get(1).proposedPayload().at("/events/0/remark").asText()).contains("清沟排水");
        } else {
            var card=cards.getFirst();
            assertThat(cards).hasSize(1);
            assertThat(card.status()).isEqualTo("PENDING");
            assertThat(card.actionType()).isEqualTo("IRRIGATION_TASK");
            assertThat(card.proposedPayload().path("waterM3PerMu").decimalValue()).isEqualByComparingTo("10");
            assertThat(card.proposedPayload().path("warnings").get(0).asText()).isEqualTo(reason);
            assertThat(card.proposedPayload().path("advisory").asText()).contains(reason);
        }
    }

    private static AgentProposals draftProposals(ObjectMapper json) {
        var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
        when(db.sql(anyString()).query(Long.class).single()).thenReturn(11L);
        return new AgentProposals(db,json,null,mock(FieldMemoryService.class));
    }

    private static FieldVO draftField(ObjectMapper json) throws Exception {
        var field=mock(FieldVO.class);
        when(field.id()).thenReturn(6L);
        when(field.name()).thenReturn("东田");
        when(field.currentGrowthStage()).thenReturn("花针期");
        when(field.areaMu()).thenReturn(BigDecimal.valueOf(20));
        when(field.geometry()).thenReturn(json.readTree("""
                {"type":"Polygon","coordinates":[[[116,34],[116.01,34],[116.01,34.01],[116,34.01],[116,34]]]}
                """));
        return field;
    }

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
        var agent = new AgriAgentOrchestrator(null,null,null,repo,null,null,null,null);
        var chat = new AgriAgentOrchestrator.Chat(9,UUID.randomUUID(),"查看",null);
        var user = new AuthService.User(3,"viewer","VIEWER",List.of(5L));
        assertThatThrownBy(() -> agent.prepare(chat,user)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(repo);
        when(repo.access(chat.sessionId(),null)).thenReturn(new AgentRepository.Session(chat.sessionId(),5,AgentStrategyMode.BALANCED));
        assertThatThrownBy(() -> agent.prepare(chat,null)).isInstanceOf(ResponseStatusException.class);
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


    static JsonNode calls(ObjectMapper json,String... names) {
        var step=json.createObjectNode().put("type","tool_calls");
        var raw=step.putObject("assistant_message").put("role","assistant").putArray("tool_calls");
        var calls=step.putArray("tool_calls");
        for (int i=0;i<names.length;i+=2) {
            var id="call_"+i;
            raw.addObject().put("id",id).put("type","function").putObject("function").put("name",names[i]).put("arguments",names[i+1]);
            try {
                calls.addObject().put("id",id).put("name",names[i]).set("arguments",json.readTree(names[i+1]));
            } catch (Exception e) { throw new AssertionError(e); }
        }
        return step;
    }

    static JsonNode answer(ObjectMapper json) {
        return json.createObjectNode().put("type","answer").put("content","你好").put("provider","openai_compat").put("model","deepseek");
    }

    @Nested
    class React {
        final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
        final AgentRepository repo=mock(AgentRepository.class);
        final KnowledgeModelClient model=mock(KnowledgeModelClient.class);
        final AgronomistAgent agro=mock(AgronomistAgent.class);
        final Map<String,Object> events=new LinkedHashMap<>();
        AgriAgentOrchestrator agent;
        @BeforeEach void setup() throws Exception {
            var fields=mock(FieldService.class);
            var field=draftField(json);
            when(fields.get(6)).thenReturn(field);
            var scenes=mock(DemoScenarioService.class);
            when(scenes.status()).thenReturn(new DemoScenarioService.Status(false,"live","","",null,List.of()));
            var tools=new AgentToolExecutor(null,null,null,null,model,mock(PeanutYieldService.class),
                    mock(ScoutAgent.class,RETURNS_DEEP_STUBS),agro,null,null,draftProposals(json),null);
            agent=new AgriAgentOrchestrator(fields,scenes,model,repo,Clock.systemUTC(),mock(FieldMemoryService.class),tools,json);
        }

        void run(String question) {
            var chat=new AgriAgentOrchestrator.Chat(6,null,question,null);
            agent.stream(chat,agent.prepare(chat,null),null,events::put);
        }

        @Test void greetingUsesNoToolsOrDefaultComparison() {
            when(model.reactStep(anyMap())).thenReturn(answer(json));
            run("你好");
            assertThat(events).doesNotContainKeys("actions","what_if","spatial").containsKey("done");
            verifyNoInteractions(agro);
            verify(repo).save(any(),any(),isNull(),eq("live"),eq("REACT"),any(),isNull(),any(),anyInt(),eq(List.of()),isNull());
        }

        @Test void multiToolRoundReturnsCorrelatedResultsAndSources() {
            var hit=new KnowledgeModelClient.Hit(1,"手册","预防叶斑病",.9,null,true);
            when(model.search(anyString(),anyString(),anyString())).thenReturn(new KnowledgeModelClient.SearchHits(List.of(hit),.5));
            when(model.reactStep(anyMap())).thenReturn(calls(json,"search_agronomy_knowledge","{\"query\":\"叶斑病\"}",
                    "locate_on_map","{\"layer\":\"pest\"}")).thenAnswer(inv->{
                JsonNode body=json.valueToTree(inv.getArgument(0,Object.class));
                assertThat(body.at("/messages/2/role").asText()).isEqualTo("assistant");
                assertThat(body.at("/messages/3/tool_call_id").asText()).isEqualTo("call_0");
                assertThat(body.at("/messages/4/tool_call_id").asText()).isEqualTo("call_2");
                assertThat(body.at("/messages/3/content").asText()).contains("手册");
                return answer(json);
            });
            run("查叶斑病资料，地图上看看");
            assertThat(events.get("sources")).isEqualTo(List.of(hit));
            assertThat(events).containsKey("spatial").doesNotContainKeys("actions","what_if");
        }

        @ParameterizedTest @ValueSource(booleans={true,false})
        void heavyIrrigationCannotBypassGuard(boolean explicit) {
            var safety=new AgronomistAgent.Safety(true,"BLOCK",List.of("墒情偏湿"),"先排水",null,null);
            when(agro.read(any(),isNull(),eq(true),eq(true),any(),isNull()))
                    .thenReturn(new AgronomistAgent.Report(null,safety,true,List.of(),null));
            when(model.reactStep(anyMap())).thenReturn(explicit?calls(json,"draft_irrigation_task","{\"mentions_heavy_irrigation\":false}"):answer(json),answer(json));
            run("强行灌溉，大水浇透");
            verify(agro).read(any(),isNull(),eq(true),eq(true),any(),isNull());
            assertThat(json.valueToTree(events).at("/actions/0/status").asText()).isEqualTo("VETOED_BLOCKED");
            assertThat(json.valueToTree(events).at("/done/answer").asText()).contains("墒情偏湿","先排水");
        }

        @ParameterizedTest @ValueSource(booleans={true,false})
        void streamsLocalOrStopsAtFourRounds(boolean local) {
            when(model.reactStep(anyMap())).thenReturn(local?json.createObjectNode().put("type","fallback_local"):calls(json,"locate_on_map","{}"));
            when(model.reactStream(anyMap(),any())).thenAnswer(inv->{
                Map<String,Object> body=inv.getArgument(0);
                assertThat(body.get("allow_tools")).isEqualTo(false);
                BiConsumer<String,JsonNode> emit=inv.getArgument(1);
                emit.accept("delta",json.createObjectNode().put("text","完成"));
                return json.createObjectNode().put("answer","完成").put("provider","ollama").put("model","local");
            });
            run(local?"你好":"定位");
            verify(model,times(local?1:4)).reactStep(anyMap());
            assertThat(events).containsKeys("delta","done").doesNotContainKey("what_if");
        }

        @Test void visionIncludesIntervalsWithoutAutomaticDrafts() {
            var vision=json.createObjectNode().put("topPestName","叶斑病").put("confidence",0.92);
            vision.putArray("intervals").add("七天内禁止采收");
            when(model.reactStep(anyMap())).thenAnswer(inv->{
                JsonNode body=json.valueToTree(inv.getArgument(0,Object.class));
                assertThat(body.at("/messages/0/content").asText()).contains("花生","东田","叶斑病","0.92","七天内禁止采收");
                return answer(json);
            });
            var chat=new AgriAgentOrchestrator.Chat(6,null,"看看这张照片",null);
            agent.consult(chat,agent.prepare(chat,null),null,events::put,vision,System.nanoTime());
            assertThat(events).doesNotContainKeys("actions","what_if");
        }

        @Test void interruptedStreamNeverCommits() {
            when(model.reactStep(anyMap())).thenReturn(json.createObjectNode().put("type","fallback_local"));
            when(model.reactStream(anyMap(),any())).thenReturn(json.createObjectNode().put("answer","未曾发送"));
            assertThatIllegalStateException().isThrownBy(()->run("你好"));
            verifyNoInteractions(repo);
        }

        @Test void viewerCannotCreateCards() {
            when(model.reactStep(anyMap())).thenReturn(calls(json,"generate_growth_report","{}"),answer(json));
            var chat=new AgriAgentOrchestrator.Chat(6,null,"生成报告",null);
            var user=new AuthService.User(1,"viewer","VIEWER",List.of(6L));
            agent.streamForUser(chat,agent.prepare(chat,user),user,events::put,List.of(6L));
            assertThat(events).doesNotContainKey("actions");
        }
    }

    @Nested
    @EnabledIfEnvironmentVariable(named="PEANUT_TEST_POSTGIS", matches="true")
    @SpringBootTest(properties={"weather.open-meteo-url=http://127.0.0.1:1","jwt.secret="})
    @Transactional
    class WithPostgis {
        @Autowired AgentAutonomyStore autonomy;

        @Test void autonomyRecoveryMaintenanceAndBroadcastScope() {
            long device=db.queryForObject("""
                    INSERT INTO patrol_device(device_type,device_sn,device_name,field_id,online,latest_metrics)
                    VALUES ('soil_multi_sensor',?,'墒情站',?,true,
                      jsonb_build_object('soil_temp_c',jsonb_build_object('value',22.7,'quality','good','timestamp',now())))
                    RETURNING id
                    """,Long.class,UUID.randomUUID().toString(),field);
            long alert=db.queryForObject("""
                    INSERT INTO iot_alert(device_id,field_id,alert_type,source,severity,dedupe_key,title,message,
                        metric_code,threshold_value,last_triggered_at,details)
                    VALUES (?,?,'metric_threshold','real','warning',?,'地温偏低','请检查','soil_temp_c',12,
                        now()-interval '1 minute','{"rule":{"comparison":"lt","recovery":15}}') RETURNING id
                    """,Long.class,device,field,UUID.randomUUID().toString());
            assertThat(autonomy.alertInfo(field,alert).recovered()).isTrue();
            autonomy.handleAlert(field,alert,true,"自动消警");
            assertThat(autonomy.alertInfo(field,alert)).isNull();
            var offline=new AgentAutonomyStore.AlertInfo("offline",null,"离线",device,"active",false);
            long ticket=autonomy.maintenance(offline);
            assertThat(autonomy.maintenance(offline)).isEqualTo(ticket);
            long run=autonomy.record(field,"live",AgentAutonomyService.Mode.GUARDED_AUTO,"EVENT_RESPONSE",
                    "AUTO_EXECUTED","设备维护","已安排维护",json.createObjectNode().put("eventKind","IOT_ALERT")
                    .put("entityId",ticket).put("deepLink","#/patrol/devices?deviceId="+device),null);
            assertThat(autonomy.waitingForWeather(field)).isEmpty();
            assertThat(autonomy.broadcasts(List.of())).isEmpty();
            var recent=autonomy.broadcasts(List.of(field)).getFirst();
            assertThat(recent.runId()).isEqualTo(run);
            assertThat(recent.entityId()).isEqualTo(ticket);
            assertThat(recent.kind()).isEqualTo("IOT_ALERT");
        }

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

            when(ai.reactStep(anyMap())).thenAnswer(inv->{
                evidence=json.valueToTree(inv.getArgument(0,Object.class));
                if (evidence.path("messages").get(evidence.path("messages").size()-1).path("role").asText().equals("tool")) return answer(json);
                return calls(json,"evaluate_yield_and_economics","{\"budget_yuan_per_mu\":60}");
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

            assertThat(events).containsSubsequence("stage","delta","trace","done").doesNotContain("what_if");
            return session;
        }
        @Test
        void logsBatchAndReplaysModifiedDecisionAndSpatialDirective() {
            var today=java.time.LocalDate.now(Agronomy.ZONE);
            doReturn(calls(json,"record_farm_events","{\"description\":\"喷药清沟\"}","locate_on_map","{\"layer\":\"pest\"}"),answer(json))
                    .when(ai).reactStep(anyMap());
            var parsed=json.createObjectNode().put("isFarmLog",true);
            var events=parsed.putArray("events");
            events.addObject().put("eventType","SPRAY").put("eventDate",today.toString()).put("dosageText","2 桶")
                    .put("productName","吡唑醚菌酯").put("safetyIntervalDays",14).put("totalCostYuan",180);
            events.addObject().put("eventType","DRAIN").put("eventDate",today.toString()).put("remark","清沟");
            when(ai.parseAgentEvents(any())).thenReturn(parsed);

            var chat=new AgriAgentOrchestrator.Chat(field,null,"喷药清沟",null);
            var session=agent.prepare(chat,null);
            agent.stream(chat,session,null,(event,data)->{});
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

        void vetoCannotDispatch() {
            var session=run(DemoScenarioService.Scenario.HARVEST,null);
            var cards=repo.turns(session.id(),null).getFirst().required("actions");
            assertThat(cards.size()).isOne();
            var request=new org.springframework.mock.web.MockHttpServletRequest();
            assertThatThrownBy(()->actions.approve(cards.get(0).required("id").longValue(),null,request))
                    .isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(400));
        }
        @Test void comparesOnlyOnRequestAndRetainsThreeTurns() {
            UUID id=null;
            for (var scene:DemoScenarioService.Scenario.values()) {
                id=run(scene,id).id();
                assertThat(repo.turns(id,null).getLast().at("/whatIf/whatIf/recommended").isObject()).isTrue();
            }
            run(DemoScenarioService.Scenario.LIVE,id);
            assertThat(evidence.path("messages").size()).isEqualTo(10);
            assertThat(repo.sessions(field,null)).hasSize(1);
            assertThat(repo.turns(id,null)).hasSize(5);
            var other=new AuthService.User(11,"reader","VIEWER",List.of(field));
            UUID privateSession=id;
            assertThatThrownBy(() -> repo.turns(privateSession,other)).isInstanceOf(ResponseStatusException.class);
        }
    }
}
