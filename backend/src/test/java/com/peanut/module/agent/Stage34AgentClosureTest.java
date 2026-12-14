package com.peanut.module.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class Stage34AgentClosureTest {
    @Test void viewerCannotWrite() {
        var request=new MockHttpServletRequest();
        request.setAttribute(AuthHttp.class.getName()+".user",new AuthService.User(1,"reader","VIEWER",List.of(1L)));
        var service=new FieldMemoryService(null,null,null,null,null);
        for (var op:List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                ()->service.create(1,null,request),()->service.patch(1,2,null,request),
                ()->service.delete(1,2,request),()->service.review(1,request)))
            assertThatThrownBy(op).isInstanceOfSatisfying(ResponseStatusException.class,
                    e->assertThat(e.getStatusCode().value()).isEqualTo(403));
    }

    @Nested
    @AutoConfigureMockMvc
    @SpringBootTest(properties={"jwt.secret=","weather.open-meteo-url=http://127.0.0.1:1",
            "spring.rabbitmq.listener.simple.auto-startup=false"})
    @EnabledIfEnvironmentVariable(named="PEANUT_TEST_AGENT_ACTIONS",matches="true")
    class Integration {
        @Autowired JdbcTemplate db;
        @Autowired MockMvc http;
        @Autowired JdbcClient jdbc;
        @Autowired AgentActionService actions;
        @Autowired AgentRepository repo;
        @Autowired AgentProposals proposals;
        @Autowired AgriAgentOrchestrator agent;
        @Autowired FieldMemoryService memories;
        @Autowired AgentValueAuditService audit;
        @Autowired ProactiveBriefingService briefing;
        @Autowired DemoScenarioService scenes;
        @Autowired FieldService fields;
        @Autowired FleetSchedulerEngine fleet;
        final MockHttpServletRequest request=new MockHttpServletRequest();
        final List<Long> ids=new ArrayList<>();
        long field;

        long fixture() {
            long id=db.queryForObject("""
                    INSERT INTO field(name,area_mu,geometry,sow_date,variety,soil_type)
                    VALUES ('东区3号田',20,ST_MakeEnvelope(116,34,116.001,34.001,4326),current_date-40,'花育25号','壤土')
                    RETURNING id
                    """,Long.class);
            ids.add(id);
            return id;
        }

        @BeforeEach void setup() { field=fixture(); }

        @AfterEach void cleanup() {
            for (var id:ids) {
                db.update("DELETE FROM agent_action_audit WHERE field_id=?",id);
                db.update("DELETE FROM agent_session WHERE field_id=?",id);
                db.update("DELETE FROM field WHERE id=?",id);
            }
        }

        @Test void scopedCalmAndTopThree() {
            var radar=mock(PeanutAgronomyRadar.class);
            var yields=mock(PeanutYieldService.class);
            var service=new ProactiveBriefingService(jdbc,scenes,radar,yields);
            var viewer=new MockHttpServletRequest();
            viewer.setAttribute(AuthHttp.class.getName()+".user",new AuthService.User(5,"v","VIEWER",List.of(field)));
            var r=mock(PeanutAgronomyRadar.RadarReport.class,RETURNS_DEEP_STUBS);
            when(r.aflatoxin().level()).thenReturn("low");
            when(r.growthControl().status()).thenReturn("closed");
            when(radar.read(field)).thenReturn(r);
            var base=mock(PeanutYieldEngine.Evaluation.class,RETURNS_DEEP_STUBS);
            when(base.sevenDayOutlook().avoidableLossYuanPerMu()).thenReturn(BigDecimal.TEN);
            when(yields.evaluate(field)).thenReturn(base);
            assertThat(service.read(viewer).calm()).isTrue();
            fixture(); fixture(); fixture();
            var scoped=new MockHttpServletRequest();
            scoped.setAttribute(AuthHttp.class.getName()+".user",new AuthService.User(6,"v","VIEWER",List.copyOf(ids)));
            int[] costs={30,70,90,50};
            for (int i=0;i<4;i++) {
                var evaluation=mock(PeanutYieldEngine.Evaluation.class,RETURNS_DEEP_STUBS);
                when(evaluation.sevenDayOutlook().avoidableLossYuanPerMu()).thenReturn(BigDecimal.valueOf(costs[i]));
                when(yields.evaluate(ids.get(i))).thenReturn(evaluation);
                when(radar.read(ids.get(i))).thenReturn(r);
            }
            var top=scenes.with(DemoScenarioService.Scenario.HARVEST,()->service.read(scoped));
            assertThat(top.items()).extracting(ProactiveBriefingService.Item::fieldId).containsExactly(ids.get(2),ids.get(1),ids.get(3));
            assertThat(top.riskFieldCount()).isEqualTo(4);
            assertThat(scenes.with(DemoScenarioService.Scenario.HARVEST,()->briefing.read(viewer)).items()).hasSize(1);
        }

        @Test void saveByApprovalAndManage() {
            var chat=new AgriAgentOrchestrator.Chat(field,null,"记住东区3号田西头地势低洼爱积水",null);
            var session=agent.prepare(chat,null);
            agent.stream(chat,session,null,(k,v)->{});
            var card=repo.turns(session.id(),null).getFirst().at("/actions/0");
            assertThat(card.path("actionType").asText()).isEqualTo("MEMORY_SAVE");
            assertThat(memories.active(field)).isEmpty();
            var receipt=actions.approve(card.required("id").longValue(),null,request);
            assertThat(receipt.path("status").asText()).as(receipt.toString()).isEqualTo("EXECUTED");
            long id=receipt.required("linkedEntityId").longValue();
            assertThat(memories.active(field).getFirst()).contains("积水");
            memories.patch(field,id,repo.tree(Map.of("active",false,"content","低洼")),request);
            assertThat(memories.active(field)).isEmpty();
            assertThat(memories.list(field,request).getFirst().path("content").asText()).isEqualTo("低洼");
            memories.delete(field,id,request);
            assertThat(memories.list(field,request)).isEmpty();
        }

        @Test void storyboardAndExpiredNotes() throws Exception {
            memories.create(field,repo.tree(Map.of("title","旧提醒","content","已过期","memoryType","HARDWARE_NOTE",
                    "expiresAt","2020-01-01T00:00:00+08:00")),request);
            assertThat(memories.list(field,request).getFirst().get("expired").booleanValue()).isTrue();
            assertThat(memories.active(field)).isEmpty();
            var note=proposals.schedule(field,LocalDate.now(Agronomy.ZONE),"INSPECT","巡田");
            repo.insertAction(null,"live",note);
            assertThat(actions.approve(note.id(),null,request).path("status").textValue()).isEqualTo("EXECUTED");
            db.update("INSERT INTO agent_action_audit(field_id,action_type,status,veto_reason) VALUES (?,'VETOED_BLOCKED','VETOED_BLOCKED','暂停灌溉')",field);
            var result=http.perform(get("/api/fields/"+field+"/storyboard")).andExpect(status().isOk()).andReturn();
            assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                    .contains("Agent 协同","红线拦截");
            http.perform(get("/api/agent/value-audit").param("fieldId",Long.toString(field))).andExpect(status().isOk());
            http.perform(get("/api/agent/fields/"+field+"/memories")).andExpect(status().isOk());
        }

        @Test void emptyAndPartialFleet() {
            var mode=AgentStrategyMode.BALANCED;
            assertThat(fleet.schedule(List.of(),null,null,mode,false,false,LocalDate.now()).spatial().priorityPins()).isEmpty();
            var result=scenes.with(DemoScenarioService.Scenario.FLOWERING,()->fleet.schedule(List.of(field),
                    BigDecimal.valueOf(400),null,mode,false,true,LocalDate.now()));
            assertThat(result.plan().items().getFirst().status()).isEqualTo("PARTIAL");
            assertThat(result.cards().getFirst().proposedPayload().required("treatedAreaMu").decimalValue()).isEqualByComparingTo("10");
        }

        @Test void continuousReductionAndAudit() {
            var preview=new OperationsAgent.Preview("IRRIGATION_AND_CALCIUM",BigDecimal.ONE,BigDecimal.TEN,
                    BigDecimal.valueOf(200),null,null,"补水",new OperationsAgent.Devices(1,1),null);
            for (int i=0;i<2;i++) {
                db.update("""
                        INSERT INTO irrigation_device(field_id,device_sn,online,access_mode,zone_count,last_seen_at,max_flow_lmin)
                        VALUES (?,?,true,'simulated',4,now(),500)
                        """,field,"sim-"+UUID.randomUUID());
                var card=proposals.task(fields.get(field),preview,true,AgentStrategyMode.BALANCED);
                repo.insertAction(null,"flowering_drought",card);
                var payload=(ObjectNode)card.proposedPayload();
                payload.put("waterM3PerMu",8).put("totalWaterM3",160).put("acknowledgeWarnings",true);
                var result=scenes.with(DemoScenarioService.Scenario.FLOWERING,()->actions.approve(card.id(),payload,request));
                assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("EXECUTED");
                db.update("UPDATE irrigation_device SET online=false WHERE field_id=?",field);
            }
            assertThat(memories.scale(field).orElseThrow()).isEqualByComparingTo("0.8");
            var next=proposals.task(fields.get(field),preview,true,AgentStrategyMode.BALANCED).proposedPayload();
            assertThat(next.required("totalWaterM3").decimalValue()).isEqualByComparingTo("160");
            assertThat(next.required("waterM3PerMu").decimalValue()).isEqualByComparingTo("8");
            assertThat(next.path("advisory").asText()).contains("习惯记忆");
            var preference=memories.list(field,request).getFirst().get("id").longValue();
            memories.patch(field,preference,repo.tree(Map.of("active",false)),request);
            assertThat(proposals.task(fields.get(field),preview,true,AgentStrategyMode.BALANCED).proposedPayload()
                    .required("waterM3PerMu").decimalValue()).isEqualByComparingTo("10");
            var stats=audit.read(field,request);
            assertThat(stats.at("/counts/modifiedApprovedCount").asInt()).isEqualTo(2);
            assertThat(stats.at("/impact/estimatedWaterSavedPct").decimalValue()).isEqualByComparingTo("20");
            for (int i=0;i<2;i++) scenes.with(DemoScenarioService.Scenario.FLOWERING,()->memories.review(field,request));
            assertThat(memories.list(field,request)).hasSize(3);
            assertThat(audit.read(field,request).at("/counts/modifiedApprovedCount").asInt()).isEqualTo(2);
        }

        @Test void gainOnlyForExecutedPrimaryAction() {
            var chat=new AgriAgentOrchestrator.Chat(field,null,"预算60元/亩，比较方案",null);
            var session=agent.prepare(chat,null);
            scenes.with(DemoScenarioService.Scenario.FLOWERING,()->{
                agent.stream(chat,session,null,(k,v)->{});
                return null;
            });
            var turn=repo.turns(session.id(),null).getFirst();
            var expected=turn.at("/whatIf/whatIf/recommended/savedYuanPerMu").decimalValue();
            assertThat(expected).isPositive();
            assertThat(db.queryForObject("SELECT sum(expected_gain_yuan_per_mu) FROM agent_action_audit WHERE field_id=?",
                    BigDecimal.class,field)).isEqualByComparingTo(expected);
            db.update("""
                    INSERT INTO agent_action_audit(field_id,action_type,status,expected_gain_yuan_per_mu,reflection_json)
                    VALUES (?,'FARM_EVENT_BATCH','EXECUTED',43.21,'{"decision":"APPROVED"}'),
                    (?,'VETOED_BLOCKED','VETOED_BLOCKED',90,null),(?,'FARM_EVENT_BATCH','REJECTED',30,null)
                    """,field,field,field);
            var stats=audit.read(field,request);
            assertThat(stats.at("/counts/approvedCount").asInt()).isOne();
            assertThat(stats.at("/counts/vetoBlockedCount").asInt()).isOne();
            assertThat(stats.at("/counts/rejectedCount").asInt()).isOne();
            assertThat(stats.at("/impact/cumulativeEstimatedSavedYuanPerMu").decimalValue()).isEqualByComparingTo("43.21");
            assertThat(stats.at("/impact/estimatedWaterSavedPct").isNull()).isTrue();
        }
    }
}
