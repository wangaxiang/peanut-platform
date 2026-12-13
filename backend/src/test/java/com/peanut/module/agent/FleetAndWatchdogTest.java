package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.DemoScenarioService;
import com.peanut.module.field.FieldVO;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static java.math.BigDecimal.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FleetAndWatchdogTest {
    private FleetSchedulerEngine.Assessment assessment(long id) {
        var field=mock(FieldVO.class);
        when(field.name()).thenReturn("测试地块"+id);
        when(field.areaMu()).thenReturn(valueOf(40));
        return new FleetSchedulerEngine.Assessment(field,null,null,null,"资源不足");
    }
    private FleetSchedulerEngine.Candidate plan(long id,long cost,long hours,long saved,boolean partial) {
        return new FleetSchedulerEngine.Candidate(id,"IRRIGATION_AND_CALCIUM",partial?"半田先行":"全田",
                partial?valueOf(0.5):ONE,valueOf(cost),valueOf(hours),valueOf(saved),"测试");
    }
    @Test void budgetAndHoursSelectDensestAndPartial() {
        var fields=Map.of(1L,assessment(1),2L,assessment(2),3L,assessment(3));
        var choices=List.of(plan(1,1200,4,4800,false),plan(1,600,2,2400,true),
                plan(2,1400,4,8400,false),plan(2,700,2,4200,true),plan(3,1000,8,2000,false));
        var result=FleetSchedulerEngine.allocate(fields,choices,valueOf(2000),valueOf(6));
        assertThat(result.items()).extracting(FleetSchedulerEngine.Item::fieldId).containsExactly(2L,1L,3L);
        assertThat(result.items()).extracting(FleetSchedulerEngine.Item::status).containsExactly("SCHEDULED","PARTIAL","DEFERRED");
        assertThat(result.usedBudgetYuan()).isEqualByComparingTo("2000");
        assertThat(result.usedPumpHours()).isEqualByComparingTo("6");
        assertThat(result.totalRescuedYuan()).isEqualByComparingTo("10800");
    }
    @Test void largerRescueReplacesGreedySelection() {
        var result=FleetSchedulerEngine.allocate(Map.of(1L,assessment(1),2L,assessment(2)),
                List.of(plan(1,1000,2,4000,false),plan(2,2000,4,7000,false)),valueOf(2000),null);
        assertThat(result.items().getFirst().fieldId()).isEqualTo(2);
    }
    @Test void singleFieldNeverInventsOtherFields() {
        var result=FleetSchedulerEngine.allocate(Map.of(7L,assessment(7)),List.of(plan(7,100,2,300,false)),null,ZERO);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().getFirst().status()).isEqualTo("DEFERRED");
        assertThat(result.summary()).contains("当前基地登记 1 块田，新增更多地块后自动启用跨田抢险排序");
    }
    @Test void viewerCannotWrite() {
        var viewer=new MockHttpServletRequest();
        viewer.setAttribute(AuthHttp.class.getName()+".user",new AuthService.User(1,"reader","VIEWER",List.of(1L)));
        var service=mock(WatchdogService.class,CALLS_REAL_METHODS);
        var data=new ObjectMapper().createObjectNode().put("fieldId",1).put("enabled",false);
        for (var call:List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                ()->service.create(data,viewer),()->service.patch(1,data,viewer),()->service.delete(1,viewer),
                ()->service.evaluate(viewer),()->service.acknowledge(1,viewer))) {
            assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                    e->assertThat(e.getStatusCode().value()).isEqualTo(403));
        }
    }
    @Test void noGuessOnIncompleteForecastOrBoundary() {
        var rule=new ObjectMapper().createObjectNode().put("operator","lt").put("threshold",50)
                .put("growthStageFilter","花针期").put("requireDryWeather12h",true);
        assertThat(WatchdogService.matches(rule,"花针期",43d,true)).isTrue();
        assertThat(WatchdogService.matches(rule,"花针期",50d,true)).isFalse();
        assertThat(WatchdogService.matches(rule,"苗期",43d,true)).isFalse();
        assertThat(WatchdogService.matches(rule,"花针期",43d,false)).isFalse();
        assertThat(WatchdogService.matches(rule,"花针期",null,true)).isFalse();
    }

    @Nested
    @AutoConfigureMockMvc
    @SpringBootTest(properties={"jwt.secret=","weather.open-meteo-url=http://127.0.0.1:1",
            "spring.rabbitmq.listener.simple.auto-startup=false"})
    @EnabledIfEnvironmentVariable(named="PEANUT_TEST_AGENT_ACTIONS",matches="true")
    @Transactional
    class Integration {
        @Autowired JdbcTemplate db;
        @Autowired AgentActionService actions;
        @Autowired AgriAgentOrchestrator agent;
        @Autowired AgentRepository repo;
        @Autowired WatchdogService watchdogs;
        @Autowired DemoScenarioService scenes;
        @Autowired ApplicationEventPublisher publisher;
        @Autowired MockMvc http;
        final MockHttpServletRequest request=new MockHttpServletRequest();

        long field(String name) {
            return db.queryForObject("""
                    INSERT INTO field(name,area_mu,geometry,sow_date,variety,soil_type)
                    VALUES (?,20,ST_MakeEnvelope(116,34,116.001,34.001,4326),current_date-40,'花育25号','壤土')
                    RETURNING id
                    """,Long.class,name);
        }

        @Test void setupApprovalAndScenarioTriggerOnce() throws Exception {
            long id=field("东区3号田");
            var chat=new AgriAgentOrchestrator.Chat(id,null,"盯着东区3号田：花针期土壤含水量低于50% FC且未来没雨，就自动起草补钙滴灌单发给我审",null);
            var session=agent.prepare(chat,null);
            agent.stream(chat,session,null,(k,v)->{});
            var card=repo.turns(session.id(),null).getFirst().at("/actions/0");
            assertThat(card.path("actionType").asText()).isEqualTo("WATCHDOG_CREATE");
            assertThat((List<?>)watchdogs.list(id,request).get("rules")).isEmpty();
            var result=actions.approve(card.get("id").asLong(),null,request);
            assertThat(result.path("status").asText()).isEqualTo("EXECUTED");
            long rule=result.required("linkedEntityId").longValue();
            try {
                http.perform(put("/api/demo/scenario").contentType("application/json")
                        .content("{\"code\":\"flowering_drought\"}")).andExpect(status().isOk());
            } finally {
                http.perform(put("/api/demo/scenario").contentType("application/json")
                        .content("{\"code\":\"live\"}")).andExpect(status().isOk());
            }
            var rows=repo.tree(watchdogs.list(id,request)).get("events");
            assertThat(rows.size()).isEqualTo(1);
            assertThat(rows.at("/0/action/status").asText()).isEqualTo("PENDING");
            assertThat(rows.at("/0/action/actionType").asText()).isEqualTo("IRRIGATION_TASK");
            var second=scenes.with(DemoScenarioService.Scenario.FLOWERING,()->watchdogs.evaluate(request));
            assertThat((List<?>)second.get("events")).isEmpty();
            watchdogs.acknowledge(rows.at("/0/id").asLong(),request);
            assertThat((List<?>)watchdogs.list(id,request).get("events")).isEmpty();
            assertThat(watchdogs.patch(rule,new ObjectMapper().createObjectNode().put("enabled",false).put("threshold",51),request)
                    .path("enabled").booleanValue()).isFalse();
            watchdogs.delete(rule,request);
        }

        @Test void cooldownIsIndependentForEachScenarioAndScope() {
            long id=field("哨兵测试田");
            var json=new ObjectMapper();
            long rule=watchdogs.create(json.createObjectNode().put("fieldId",id)
                    .put("naturalText","盯住地温，高于20度就提醒巡田"),request);
            var limited=new MockHttpServletRequest();
            limited.setAttribute(AuthHttp.class.getName()+".user",new AuthService.User(5,"operator","OPERATOR",List.of()));
            assertThat((List<?>)watchdogs.list(null,limited).get("rules")).isEmpty();
            assertThatThrownBy(()->watchdogs.delete(rule,limited)).isInstanceOf(ResponseStatusException.class);
            for (var scene:List.of(DemoScenarioService.Scenario.FLOWERING,DemoScenarioService.Scenario.HARVEST)) {
                assertThat((List<?>)scenes.with(scene,()->watchdogs.evaluate(limited)).get("events")).isEmpty();
                publisher.publishEvent(scene);
                publisher.publishEvent(scene);
            }
            assertThat((List<?>)watchdogs.list(id,request).get("events")).hasSize(2);
        }

        @Test void fleetIsScopedAndPersistsCardsForTheirOwnFields() {
            long first=field("东区"),second=field("西区");
            field("无权地块");
            var chat=new AgriAgentOrchestrator.Chat(first,null,"全基地总预算2000元排班",null);
            var user=new AuthService.User(8,"operator","OPERATOR",List.of(first,second));
            var session=agent.prepare(chat,user);
            var events=new ArrayList<String>();
            scenes.with(DemoScenarioService.Scenario.FLOWERING,()->{
                agent.stream(chat,session,user.id(),(k,v)->events.add(k),user.fieldIds());
                return null;
            });
            assertThat(events).containsSubsequence("fleet_plan","actions","spatial","meta","delta","done");
            var row=repo.turns(session.id(),user).getFirst();
            var restricted=new AuthService.User(8,"operator","OPERATOR",List.of(first));
            assertThatThrownBy(()->repo.turns(session.id(),restricted)).isInstanceOf(ResponseStatusException.class);
            assertThat(row.at("/fleetPlan/scopeFieldCount").asInt()).isEqualTo(2);
            assertThat(row.at("/spatialDirective/priorityPins").size()).isEqualTo(2);
            assertThat(row.get("actions").size()).isEqualTo(2);
            for (JsonNode action:row.get("actions"))
                assertThat(action.get("fieldId")).isEqualTo(action.at("/proposedPayload/fieldId"));
        }
    }
}
