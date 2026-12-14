package com.peanut.module.agent;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.field.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

// Disposable PostGIS and a local AI service only.
@SpringBootTest(properties={"jwt.secret=","weather.open-meteo-url=http://127.0.0.1:1",
        "spring.rabbitmq.listener.simple.auto-startup=false"})
@EnabledIfEnvironmentVariable(named="PEANUT_TEST_AGENT_ACTIONS",matches="true")
class AgentActionIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired AgentActionService actions;
    @Autowired AgriAgentOrchestrator agent;
    @Autowired AgentRepository repo;
    @Autowired FieldService fields;
    @Autowired AgentProposals proposals;
    @Autowired DemoScenarioService scenarios;
    @SpyBean FieldMemoryService memories;
    final MockHttpServletRequest request=new MockHttpServletRequest();
    Long field;

    @BeforeEach
    void createField() {
        field=db.queryForObject("""
                INSERT INTO field(name,area_mu,geometry,sow_date,variety,soil_type)
                VALUES ('东区3号田',20,ST_MakeEnvelope(116,34,116.001,34.001,4326),current_date-40,'花育25号','壤土')
                RETURNING id
                """,Long.class);
    }

    @AfterEach
    void removeFixture() {
        if (field==null) return;
        db.update("DELETE FROM agent_action_audit WHERE field_id=?",field);
        db.update("DELETE FROM agent_session WHERE field_id=?",field);
        db.update("DELETE FROM field WHERE id=?",field);
    }

    @Test
    void invalidBatchRollsBackEventsAndMemoryAndCanBeRetried() {
        var chat=new AgriAgentOrchestrator.Chat(field,null,"刚给东区3号田打完 2 桶吡唑醚菌酯花了 180 块，顺便把西边排水沟清了",null);
        var session=agent.prepare(chat,null);
        agent.stream(chat,session,null,(k,v)->{});
        var card=repo.turns(session.id(),null).getFirst().at("/actions/0");
        var payload=card.required("proposedPayload");
        assertThat(payload.at("/events/0/productName").asText()).isEqualTo("吡唑醚菌酯");
        assertThat(payload.at("/events/1/eventType").asText()).isEqualTo("DRAIN");
        ((ObjectNode)payload.at("/events/1")).put("totalCostYuan",-1);
        long id=card.required("id").longValue();
        assertThatThrownBy(()->actions.approve(id,payload,request))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class).hasMessageContaining("费用");
        assertThat(db.queryForObject("SELECT status FROM agent_action_audit WHERE id=?",String.class,id))
                .isEqualTo("PENDING");
        for (String table:List.of("farm_event","agent_field_memory"))
            assertThat(db.queryForObject("SELECT count(*) FROM "+table+" WHERE field_id=?",Long.class,field)).isZero();
        assertThat(actions.approve(id,null,request).path("status").asText()).isEqualTo("EXECUTED");
    }

    @Test
    void createsRealDraftAndTaskForSimulatedController() {
        db.update("""
                INSERT INTO irrigation_device(field_id,device_sn,online,access_mode,zone_count,last_seen_at)
                VALUES (?,?,true,'simulated',4,now())
                """,field,"sim-"+UUID.randomUUID());
        var plan=new OperationsAgent.Preview("IRRIGATION_AND_CALCIUM",BigDecimal.ONE,BigDecimal.valueOf(15),
                BigDecimal.valueOf(300),null,null,"缺少补钙处方",new OperationsAgent.Devices(1,1),null);
        var cards=proposals.propose(fields.get(field),"滴灌",mock(AgronomistAgent.Report.class,RETURNS_DEEP_STUBS),
                plan,LocalDate.now(Agronomy.ZONE),true,AgentStrategyMode.BALANCED);
        assertThat(cards).hasSize(2);
        for (var card:cards) db.update("""
                INSERT INTO agent_action_audit(id,field_id,scenario_key,action_type,safety_level,proposed_payload_json)
                VALUES (?,?,'flowering_drought',?,?,CAST(? AS jsonb))
                """,card.id(),field,card.actionType(),card.safetyLevel(),card.proposedPayload().toString());
        JsonNode draft=actions.approve(cards.get(1).id(),null,request);
        assertThat(draft.path("status").asText()).as(draft.toString()).isEqualTo("EXECUTED");
        assertThat(draft.path("decision").asText()).isEqualTo("APPROVED");
        assertThat(db.queryForObject("SELECT status FROM prescription_map WHERE id=?",String.class,
                draft.required("linkedEntityId").longValue())).isEqualTo("draft");
        var payload=(ObjectNode)cards.getFirst().proposedPayload();
        payload.put("acknowledgeWarnings",true).put("operatorNote","复核过现场阀区");
        long device=payload.required("deviceId").longValue();
        long action=cards.getFirst().id();
        db.update("UPDATE irrigation_device SET online=false WHERE id=?",device);
        assertThatThrownBy(()->scenarios.with(DemoScenarioService.Scenario.FLOWERING,
                ()->actions.approve(action,payload,request)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error->assertThat(error.getStatusCode().value()).isEqualTo(409));
        assertThat(db.queryForObject("SELECT status FROM agent_action_audit WHERE id=?",String.class,action))
                .isEqualTo("PENDING");
        db.update("UPDATE irrigation_device SET online=true WHERE id=?",device);
        doThrow(new IllegalStateException("学习服务不可用")).when(memories).learnFromEdit(field);
        var task=scenarios.with(DemoScenarioService.Scenario.FLOWERING,
                ()->actions.approve(cards.getFirst().id(),payload,request));
        assertThat(task.path("status").asText()).as(task.toString()).isEqualTo("EXECUTED");
        assertThat(task.path("linkedEntityType").asText()).isEqualTo("IRRIGATION_TASK");
        verify(memories).learnFromEdit(field);
        assertThat(db.queryForObject("SELECT is_simulated FROM irrigation_task WHERE id=?",Boolean.class,
                task.required("linkedEntityId").longValue())).isTrue();
    }
}
