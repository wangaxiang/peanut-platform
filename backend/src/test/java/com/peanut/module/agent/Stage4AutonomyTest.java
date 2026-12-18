package com.peanut.module.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.peanut.module.prescription.PrescriptionService;
import com.peanut.module.patrol.PatrolTask;
import com.peanut.module.patrol.PatrolFlight;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.*;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class Stage4AutonomyTest {
    private static final long FIELD=6;
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final AgentAutonomyStore store=mock(AgentAutonomyStore.class);
    private final AgentRepository repo=mock(AgentRepository.class);
    private final AgentActionService actions=mock(AgentActionService.class);
    private final FieldMemoryService memories=mock(FieldMemoryService.class);
    private final DemoScenarioService scenarios=mock(DemoScenarioService.class);
    private final PeanutAgronomyRadar.RadarReport radar=mock(PeanutAgronomyRadar.RadarReport.class,RETURNS_DEEP_STUBS);
    private final ArrayList<JsonNode> logs=new ArrayList<>();
    private ObjectNode payload;
    private double probability=10;
    private double rainfall=0;
    private AgentAutonomyService service;
    private final AgentProposals proposals=mock(AgentProposals.class);
    private final FieldWeather weather=mock(FieldWeather.class);
    private final com.peanut.module.patrol.PatrolService patrol=mock(com.peanut.module.patrol.PatrolService.class);
    private final PrescriptionService prescriptions=mock(PrescriptionService.class);
    private final AgentAutonomyNotifier notifier=mock(AgentAutonomyNotifier.class);
    private final AgentMorningBrief briefs=mock(AgentMorningBrief.class);

    @BeforeEach
    void setup() {
        var fields=mock(FieldService.class);
        var yields=mock(PeanutYieldService.class);
        var scout=mock(ScoutAgent.class);
        var agronomist=mock(AgronomistAgent.class);
        var economics=mock(EconomistAgent.class);
        var operations=mock(OperationsAgent.class);
        var manager=mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(i->mock(TransactionStatus.class));
        service=new AgentAutonomyService(store,repo,json,fields,yields,scout,agronomist,economics,operations,
                proposals,actions,memories,scenarios,weather,notifier,
                new TransactionTemplate(manager),Clock.fixed(Instant.parse("2026-07-15T00:00:00Z"),ZoneOffset.UTC),patrol,briefs,prescriptions);
        var rx=json.createObjectNode().put("id",52);
        rx.putArray("guardrails").addObject().put("level","ok");
        when(prescriptions.createInternal(any())).thenReturn(rx);

        var field=mock(FieldVO.class);
        when(field.name()).thenReturn("东田");
        when(field.id()).thenReturn(FIELD);
        when(field.currentGrowthStage()).thenReturn("花针期");
        when(field.areaMu()).thenReturn(BigDecimal.TEN);
        when(fields.get(FIELD)).thenReturn(field);
        var soil=mock(FieldOverview.Metrics.class);
        when(soil.moistureSource()).thenReturn("real");
        when(soil.relativeFcPct()).thenReturn(30d);
        when(scout.read(eq(FIELD),any(),anyBoolean())).thenAnswer(i->new ScoutAgent.Report(
                new ScoutAgent.Reading(soil,"实测",null,probability,rainfall,null,0,null),null));
        when(radar.priorityAction().level()).thenReturn("high");
        when(radar.priorityAction().summary()).thenReturn("地块缺墒");
        when(radar.aflatoxin().level()).thenReturn("low");
        var agro=new AgronomistAgent.Report(radar,new AgronomistAgent.Safety(false,"PASS",List.of(),null,
                BigDecimal.ZERO,"观测"),false,List.of(),null);
        when(agronomist.read(eq(field),isNull(),eq(false),eq(true),any(),any())).thenReturn(agro);
        var option=new EconomistAgent.Option("IRRIGATION_AND_CALCIUM","滴灌",BigDecimal.ONE,BigDecimal.TEN,
                BigDecimal.TEN,BigDecimal.valueOf(45),BigDecimal.ONE,BigDecimal.TEN,true,true,"复核墒情",true);
        when(economics.compare(any(),any(),eq(agro),eq(AgentStrategyMode.BALANCED),isNull(),eq(true),eq(true)))
                .thenReturn(new EconomistAgent.Report(new EconomistAgent.WhatIf(option,option,BigDecimal.valueOf(45),"估算"),
                        List.of(option),null));
        when(operations.preview(eq(field),eq(AgentStrategyMode.BALANCED),eq(option),any(),isNull()))
                .thenReturn(new OperationsAgent.Report(null,null));
        payload=json.createObjectNode().put("fieldId",FIELD).put("mode","water_only").put("deviceId",8)
                .put("waterM3PerMu",new BigDecimal("0.20")).put("treatedAreaMu",10).put("totalWaterM3",2)
                .put("maxFlowLMin",40).put("durationMin",50);
        payload.putArray("zoneIds").add(1);
        when(proposals.propose(eq(field),anyString(),eq(agro),isNull(),any(),anyBoolean(),eq(AgentStrategyMode.BALANCED)))
                .thenReturn(List.of(new AgentProposals.Card(9,FIELD,"IRRIGATION_TASK","L3","PENDING",null,payload)));
        when(weather.daily(eq(FIELD),anyString(),isNull())).thenReturn(new FieldWeather.Forecast(List.of(),List.of(),null,false,null,null));
        when(scenarios.live(any())).thenAnswer(i->i.<Supplier<?>>getArgument(0).get());
        when(scenarios.with(any(),any())).thenAnswer(i->i.<Supplier<?>>getArgument(1).get());
        when(scenarios.status()).thenReturn(new DemoScenarioService.Status(false,"live","实况","",null,List.of()));
        when(store.fields(null)).thenReturn(List.of(FIELD));
        when(store.lock(FIELD,true)).thenReturn(true);
        when(store.online(FIELD,8)).thenReturn(true);
        when(weather.hasCurrentRainOutlook(FIELD)).thenReturn(true);
        when(store.charged(eq(FIELD),anyLong(),any())).thenReturn(BigDecimal.ZERO);
        when(store.estimatedWaterCost(eq(FIELD),any())).thenReturn(BigDecimal.valueOf(3));
        when(store.startAcknowledged(44)).thenReturn(true);
        when(actions.approveAutomatic(eq(9L),eq(FIELD),any())).thenReturn(json.createObjectNode().put("linkedEntityId",44));
        when(store.record(eq(FIELD),anyString(),any(),anyString(),anyString(),anyString(),anyString(),any(),nullable(Long.class)))
                .thenAnswer(i->{
                    logs.add(json.createObjectNode().put("runType",i.<String>getArgument(3)).put("status",i.<String>getArgument(4))
                            .put("summary",i.<String>getArgument(6)).put("fieldId",FIELD).put("id",logs.size()+1).set("metrics",i.<JsonNode>getArgument(7)));
                    return (long)logs.size();
                });
        when(store.run(anyLong())).thenAnswer(i->logs.get(i.<Long>getArgument(0).intValue()-1));
    }

    @AfterEach
    void stopWorker() {
        service.stop();
    }

    @Test
    void incomingSignalsUseLiveScopeAndTwoHourCooldown() throws Exception {
        mode(AgentAutonomyService.Mode.SEMI_AUTO);
        var checked=new CountDownLatch(2);
        var checkedBefore=new AtomicBoolean();
        when(store.alert(FIELD,100)).thenReturn(AgentAutonomyStore.Alert.INACTIVE);
        when(store.recentlyHandled(any(),any())).thenAnswer(i->{
            assertThat(i.<java.time.OffsetDateTime>getArgument(1).toInstant())
                    .isEqualTo(Instant.parse("2026-07-14T22:00:00Z"));
            checked.countDown();
            return checkedBefore.getAndSet(true);
        });
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.IOT_ALERT,100));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.IOT_ALERT,100));
        assertThat(checked.await(3,TimeUnit.SECONDS)).isTrue();
        assertThat(logs).extracting(run->run.path("runType").asText()).containsExactly("EVENT_RESPONSE");
        verify(scenarios,times(2)).live(any());
        verifyNoInteractions(actions);
    }

    @Test
    void advisoryOnlyRecordsAdvice() {
        mode(AgentAutonomyService.Mode.ADVISORY);
        service.morning();
        assertThat(logs).hasSize(1);
        assertThat(logs.getFirst().path("status").asText()).isEqualTo("COMPLETED");
        verifyNoInteractions(repo,actions);
    }

    @Test
    void semiAutoStagesAndDeduplicatesMorningAndAction() {
        mode(AgentAutonomyService.Mode.SEMI_AUTO);
        when(store.hasRun(eq(FIELD),eq("live"),eq("MORNING_PATROL"),any())).thenReturn(false,false,true);
        when(store.hasAction(eq(FIELD),eq("live"),eq("IRRIGATION_TASK"),any(),any())).thenReturn(false,true);
        service.morning();
        service.morning();
        service.morning();
        assertThat(logs).extracting(run->run.path("status").asText()).containsExactly("ACTION_STAGED","NO_ACTION");
        verify(repo).insertAction(isNull(),eq("live"),any());
        verifyNoInteractions(actions);
    }

    @Test
    void guardedAutoExecutesOnlyEligibleWaterAndCountsAcknowledgment() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        service.morning();
        verify(actions).approveAutomatic(eq(9L),eq(FIELD),any());
        verify(store).annotate(eq(1L),eq("AUTO_EXECUTED"),anyString(),anyString(),any());
    }

    @Test
    void confirmedPreDispatchRejectionRestoresHumanApproval() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.startAcknowledged(44)).thenReturn(false);
        when(store.restoreRejectedDispatch(9,44)).thenReturn("控制器离线");
        service.morning();
        verify(store).annotate(eq(1L),eq("ACTION_STAGED"),anyString(),contains("离线"),
                argThat(details->details.path("autoCostYuan").isNull()));
    }

    @Test
    void guardedAutoAflatoxinAndHeavyRainAreVetoed() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(radar.aflatoxin().level()).thenReturn("high","low");
        service.morning();
        probability=80;
        rainfall=16;
        service.morning();
        assertThat(logs).extracting(run->run.path("status").asText()).containsExactly("VETOED","VETOED");
        assertThat(logs.get(0).path("summary").asText()).contains("黄曲霉");
        assertThat(logs.get(1).path("summary").asText()).contains("降雨");
        verifyNoInteractions(actions,repo);
    }

    @Test
    void guardedAutoStagesWhenQuotaOrBudgetIsExceeded() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        payload.put("waterM3PerMu",new BigDecimal("0.26")).put("totalWaterM3",new BigDecimal("2.60"));
        service.morning();
        verify(store).annotate(eq(1L),eq("ACTION_STAGED"),anyString(),contains("单次"),any());
        payload.put("waterM3PerMu",new BigDecimal("0.20")).put("totalWaterM3",2);
        when(store.charged(eq(FIELD),anyLong(),any())).thenReturn(BigDecimal.valueOf(495));
        service.morning();
        verify(store).annotate(eq(2L),eq("ACTION_STAGED"),anyString(),contains("预算"),any());
        payload.put("durationMin",70);
        service.morning();
        verify(store).annotate(eq(3L),eq("ACTION_STAGED"),anyString(),contains("放水上限"),any());
        verifyNoInteractions(actions);
    }

    @Test
    void simulatedDayReturnsFourOrderedRunsWithoutDispatch() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(scenarios.active()).thenReturn(true);
        when(scenarios.snapshot()).thenReturn(DemoScenarioService.Scenario.FLOWERING);
        when(scenarios.status()).thenReturn(new DemoScenarioService.Status(true,"flowering_drought","演练","",
                LocalDate.of(2026,7,15),List.of()));
        when(store.hasAction(eq(FIELD),eq("flowering_drought"),eq("IRRIGATION_TASK"),any(),any())).thenReturn(false,true);
        when(store.pending(FIELD,"flowering_drought",List.of(9L))).thenReturn(List.of(json.createObjectNode().put("id",9L)));
        var result=service.simulate(FIELD,List.of(FIELD));
        assertThat(result.runs()).extracting(run->run.path("runType").asText())
                .containsExactly("MORNING_PATROL","EVENT_RESPONSE","AUTO_REFLECTION","EVENING_WRAP");
        assertThat(result.pendingActions()).hasSize(1);
        verifyNoInteractions(actions);
        verify(memories,never()).reviewInternal(anyLong());
    }

    @Test
    @SuppressWarnings({"unchecked","rawtypes"})
    void batchSkipsVetoAndUnacknowledgedWarning() {
        var db=mock(JdbcClient.class);
        var sql=mock(JdbcClient.StatementSpec.class);
        var mapped=mock(JdbcClient.MappedQuerySpec.class);
        when(db.sql(anyString())).thenReturn(sql);
        when(sql.param(eq("id"),any())).thenReturn(sql);
        when(sql.query(any(RowMapper.class))).thenReturn(mapped);
        var veto=json.createObjectNode().put("fieldId",FIELD).put("status","VETOED_BLOCKED");
        var warn=json.createObjectNode().put("fieldId",FIELD).put("status","PENDING");
        warn.putObject("proposedPayload").put("requiresAcknowledgement",true);
        when(mapped.optional()).thenReturn(Optional.of(veto),Optional.of(warn));
        var real=new AgentActionService(db,json,repo,null,null,memories);
        var result=real.batchApprove(List.of(11L,12L),new MockHttpServletRequest());
        assertThat(result.approved()).isEmpty();
        assertThat(result.failed()).isEmpty();
        assertThat(result.skipped()).extracting(AgentActionService.BatchItem::id).containsExactly(11L,12L);
    }

    @Test
    void customScheduleTimeAndQuietHoursControlAutoTicks() {
        // Test clock is 2026-07-15T00:00:00Z = 08:00 Asia/Shanghai
        var custom=new AgentAutonomyService.Policy(AgentAutonomyService.Mode.SEMI_AUTO,true,true,true,true,
                new BigDecimal("0.25"),BigDecimal.valueOf(500),"08:00","20:30",4,false,"22:00","06:00");
        when(store.policy(FIELD)).thenReturn(custom);
        service.scheduleTick();
        assertThat(logs).extracting(run->run.path("runType").asText()).containsExactly("MORNING_PATROL");

        logs.clear();
        var quiet=new AgentAutonomyService.Policy(AgentAutonomyService.Mode.SEMI_AUTO,true,true,true,true,
                new BigDecimal("0.25"),BigDecimal.valueOf(500),"08:00","20:30",4,true,"07:00","09:00");
        when(store.policy(FIELD)).thenReturn(quiet);
        service.scheduleTick();
        assertThat(logs).isEmpty();

        var overnight=new AgentAutonomyService.Policy(AgentAutonomyService.Mode.SEMI_AUTO,true,true,true,true,
                new BigDecimal("0.25"),BigDecimal.valueOf(500),"06:30","20:30",2,true,"22:00","06:00");
        assertThat(AgentAutonomyService.inQuietHours(overnight,java.time.LocalTime.of(23,30))).isTrue();
        assertThat(AgentAutonomyService.inQuietHours(overnight,java.time.LocalTime.of(5,59))).isTrue();
        assertThat(AgentAutonomyService.inQuietHours(overnight,java.time.LocalTime.of(6,0))).isFalse();
    }

    @Test
    void patrolNowRunsInLiveAndRejectsActiveScenario() {
        mode(AgentAutonomyService.Mode.SEMI_AUTO);
        when(store.pending(FIELD,"live",List.of(9L))).thenReturn(List.of(json.createObjectNode().put("id",9L)));
        var result=service.patrolNow(FIELD,List.of(FIELD));
        assertThat(result.runs()).hasSize(1);
        assertThat(result.runs().getFirst().path("runType").asText()).isEqualTo("MORNING_PATROL");
        assertThat(result.runs().getFirst().path("status").asText()).isEqualTo("ACTION_STAGED");
        assertThat(result.pendingActions()).hasSize(1);

        when(scenarios.active()).thenReturn(true);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->service.patrolNow(FIELD,List.of(FIELD)))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test
    void viewerCanReadTheirFieldButCannotWrite() throws Exception {
        var mvc=MockMvcBuilders.standaloneSetup(new AgentAutonomyController(service,actions)).build();
        var viewer=new AuthService.User(5,"viewer","VIEWER",List.of(FIELD));
        String key=AuthHttp.class.getName()+".user";
        when(store.policy(FIELD)).thenReturn(AgentAutonomyService.DEFAULT_POLICY);
        mvc.perform(get("/api/agent/autonomy/inbox").param("fieldId","6").requestAttr(key,viewer)).andExpect(status().isOk());
        mvc.perform(get("/api/agent/autonomy/inbox").param("fieldId","7").requestAttr(key,viewer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/agent/autonomy/recent-broadcasts").requestAttr(key,viewer)).andExpect(status().isOk());
        verify(store).broadcasts(List.of(FIELD));
        mvc.perform(get("/api/agent/autonomy/recent-broadcasts").param("fieldId","7").requestAttr(key,viewer))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/agent/autonomy/policy/6").requestAttr(key,viewer).contentType("application/json")
                .content("{\"mode\":\"ADVISORY\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/agent/autonomy/patrol-now").requestAttr(key,viewer)).andExpect(status().isForbidden());
        mvc.perform(post("/api/agent/autonomy/simulate-day").requestAttr(key,viewer)).andExpect(status().isForbidden());
        mvc.perform(post("/api/agent/actions/batch-approve").requestAttr(key,viewer).contentType("application/json")
                .content("{\"actionIds\":[9]}")).andExpect(status().isForbidden());
    }

    @Test
    void ndviThresholdAndPestSignalsDoNotSuppressEachOther() {
        mode(AgentAutonomyService.Mode.SEMI_AUTO);
        when(store.latestStress(FIELD,1)).thenReturn(new BigDecimal("14.99"));
        when(store.latestStress(FIELD,2)).thenReturn(new BigDecimal("15.0"));
        when(store.pestInfo(FIELD,3)).thenReturn(new AgentAutonomyStore.PestInfo("叶斑病","medium",false));
        when(weather.sprayWindow(FIELD)).thenReturn(new FieldWeather.SprayWindow("potential",5d,0d,0d,List.of()));
        var fertilizer=new AgentProposals.Card(11,FIELD,"PRESCRIPTION_DRAFT","L2","PENDING",null,json.createObjectNode());
        when(proposals.draft(any(),eq(false),isNull(),anyString())).thenReturn(fertilizer);
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.NDVI_READY,1));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.NDVI_READY,2));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.PEST_DETECTION,3));
        verify(prescriptions,timeout(3000)).createInternal(argThat(data->"leaf_spot".equals(data.targetPestCode())));
        verify(repo).insertAction(null,"live",fertilizer);
        verify(proposals,times(1)).draft(any(),eq(false),isNull(),anyString());
        verifyNoInteractions(actions);
    }

    @Test
    void adverseWeatherDefersSpray() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.pestInfo(FIELD,3)).thenReturn(new AgentAutonomyStore.PestInfo("叶斑病","medium",false));
        when(weather.sprayWindow(FIELD)).thenReturn(new FieldWeather.SprayWindow("avoid",25d,90d,20d,List.of()));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.PEST_DETECTION,3));
        verify(store,timeout(3000)).record(eq(FIELD),eq("live"),any(),eq("EVENT_RESPONSE"),any(),anyString(),
                contains("暂缓喷药"),any(),isNull());
        verifyNoInteractions(actions,repo);
    }

    @Test
    void dryAlertUsesGuardedWaterOnlyAndRechecksSource() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.alert(FIELD,7)).thenReturn(AgentAutonomyStore.Alert.DRY);
        when(proposals.directIrrigation(any(),any(),eq("water_only"),any(),any(),eq(false),any(),any(),any()))
                .thenReturn(List.of(new AgentProposals.Card(9,FIELD,"IRRIGATION_TASK","L3","PENDING",null,payload)));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.IOT_ALERT,7));
        verify(store,timeout(3000)).annotate(eq(1L),eq("AUTO_EXECUTED"),anyString(),anyString(),any());
        verify(store,atLeast(2)).alert(FIELD,7);
        verify(store).unacknowledgedWarning(FIELD,7);
        verify(actions).approveAutomatic(eq(9L),eq(FIELD),any());
    }

    @Test
    void unrelatedAlertNeverStartsWater() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.alert(FIELD,7)).thenReturn(AgentAutonomyStore.Alert.OTHER);
        var card=new AgentProposals.Card(17,FIELD,"ALERT_RESOLVE","L2","PENDING",null,json.createObjectNode());
        when(proposals.card(eq("ALERT_RESOLVE"),any(),isNull())).thenReturn(card);
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.IOT_ALERT,7));
        verify(repo,timeout(3000)).insertAction(null,"live",card);
        verifyNoInteractions(actions);
    }

    @Test
    void staleImageryNeedsSafeWeatherAndAnOnlineDrone() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.needsFlight(eq(FIELD),any())).thenReturn(true);
        when(weather.daily(eq(FIELD),anyString(),isNull())).thenReturn(new FieldWeather.Forecast(List.of(),List.of(),null,false,
                new FieldWeather.FlightConditions(true,false,List.of()),null));
        when(patrol.pickAvailableDroneId(FIELD)).thenReturn(Optional.of(123L));
        var payload=json.createObjectNode().put("taskName","例行巡田");
        payload.putObject("routeGeojson");
        var card=new AgentProposals.Card(17,FIELD,"PATROL_MISSION","L2","PENDING",null,payload);
        var task=mock(PatrolTask.class);
        var flight=mock(PatrolFlight.class);
        when(task.id()).thenReturn(11L);
        when(flight.id()).thenReturn(12L);
        when(flight.status()).thenReturn("flying");
        when(patrol.create(any())).thenReturn(task);
        when(patrol.newFlight(11)).thenReturn(flight);
        when(patrol.trigger(12)).thenReturn(flight);
        when(proposals.patrolMission(any(),anyString(),anyString(),any(),eq(123L))).thenReturn(card);
        when(store.flightToday(eq(FIELD),any())).thenReturn(false,true);
        service.morning();
        service.morning();
        verify(patrol).create(any());
        verify(patrol).trigger(12);
    }

    @Test
    void briefRejectsJargonAndCachesDailyFallback() {
        var model=mock(com.peanut.module.knowledge.KnowledgeModelClient.class);
        var overview=mock(FieldOverview.class);
        var field=mock(FieldVO.class);
        when(field.id()).thenReturn(FIELD);
        when(field.name()).thenReturn("东田");
        when(field.currentGrowthStage()).thenReturn("花针期");
        var soil=mock(FieldOverview.Metrics.class);
        when(soil.moistureSource()).thenReturn("real");
        when(soil.relativeFcPct()).thenReturn(30d);
        when(overview.metrics(List.of(FIELD))).thenReturn(List.of(soil));
        when(model.morningBrief(anyString(),anyMap())).thenReturn(json.createObjectNode().put("briefing","ROI 很高。L2 作业。"));
        var briefing=new AgentMorningBrief(overview,weather,model,store,Clock.systemUTC());
        var first=briefing.read(field,"live",List.of());
        assertThat(first).contains("东田","偏干").doesNotContain("ROI","L2","1+4");
        assertThat(briefing.read(field,"live",List.of())).isEqualTo(first);
        verify(model,times(1)).morningBrief(eq("东田"),anyMap());
    }

    @Test
    void activeSafetyIntervalStopsEvenGoodSprayWindow() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.pestInfo(FIELD,3)).thenReturn(new AgentAutonomyStore.PestInfo("叶斑病","medium",false));
        when(weather.sprayWindow(FIELD)).thenReturn(new FieldWeather.SprayWindow("potential",3d,0d,0d,List.of()));
        when(store.safetyInterval(FIELD)).thenReturn(true);
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.PEST_DETECTION,3));
        verify(store,timeout(3000)).record(eq(FIELD),eq("live"),any(),eq("EVENT_RESPONSE"),eq("VETOED"),anyString(),
                contains("安全间隔"),argThat(m->"#/pest?fieldId=6&detectionId=3".equals(m.path("deepLink").asText())
                        && m.path("entityId").asLong()==3),isNull());
        verify(notifier,timeout(3000)).broadcast(argThat(b->"VETOED".equals(b.status())
                && "#/pest?fieldId=6&detectionId=3".equals(b.deepLink()) && Long.valueOf(3L).equals(b.entityId())));
        verifyNoInteractions(actions,repo);
    }

    @Test
    void briefIncludesPendingPestSummary() {
        var model=mock(com.peanut.module.knowledge.KnowledgeModelClient.class);
        var overview=mock(FieldOverview.class);
        var field=mock(FieldVO.class);
        when(field.id()).thenReturn(FIELD);
        when(field.name()).thenReturn("东区3号田");
        when(field.currentGrowthStage()).thenReturn("苗期");
        var soil=mock(FieldOverview.Metrics.class);
        when(soil.moistureSource()).thenReturn("real");
        when(soil.relativeFcPct()).thenReturn(55d);
        when(overview.metrics(List.of(FIELD))).thenReturn(List.of(soil));
        when(store.pendingPests(FIELD)).thenReturn(new AgentAutonomyStore.PendingPests(2,0,"锈病"));
        when(model.morningBrief(anyString(),anyMap())).thenReturn(null);
        var briefing=new AgentMorningBrief(overview,weather,model,store,Clock.systemUTC());
        var text=briefing.read(field,"live",List.of());
        assertThat(text).contains("东区3号田","2处","锈病","演示样本");
        verify(model).morningBrief(eq("东区3号田"),argThat(map->Integer.valueOf(2).equals(map.get("pendingPestCount"))
                && "锈病".equals(map.get("latestPestName"))));
    }

    @Test
    void concurrentWarningStopsAutomaticResponseButKeepsDraft() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.alert(FIELD,7)).thenReturn(AgentAutonomyStore.Alert.DRY);
        when(store.unacknowledgedWarning(FIELD,7)).thenReturn(true);
        var water=new AgentProposals.Card(9,FIELD,"IRRIGATION_TASK","L3","PENDING",null,payload);
        when(proposals.directIrrigation(any(),any(),eq("water_only"),any(),any(),eq(false),any(),any(),any()))
                .thenReturn(List.of(water));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.IOT_ALERT,7));
        verify(store,timeout(3000)).annotate(eq(1L),eq("ACTION_STAGED"),anyString(),contains("告警"),any());
        verify(repo).insertAction(null,"live",water);
        verifyNoInteractions(actions);
    }

    @Test
    void inboxReturnsOnlyVerifiedDailyCount() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.counts(eq(FIELD),eq("live"),any())).thenReturn(java.util.Map.of("autoDoneToday",2L,"autoCompleted",5L));
        when(briefs.read(any(),eq("live"),anyList())).thenReturn("今天偏湿。暂时不用浇水。");
        var result=service.inbox(FIELD);
        assertThat(result.autoDoneToday()).isEqualTo(2);
        assertThat(result.morningBriefing()).contains("今天偏湿");
        assertThat(result.summaryCounts()).containsEntry("autoCompleted",5L);
    }

    @Test
    void demoHotspotsNeverDispatchRealSpray() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.pestInfo(FIELD,3)).thenReturn(new AgentAutonomyStore.PestInfo("叶斑病","low",true));
        when(weather.sprayWindow(FIELD)).thenReturn(new FieldWeather.SprayWindow("potential",3d,0d,0d,List.of()));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.PEST_DETECTION,3));
        verify(notifier,timeout(3000)).broadcast(argThat(b->b.entityId()==52 && b.deepLink().endsWith("prescriptionId=52")));
        verify(prescriptions).createInternal(argThat(data->Boolean.TRUE.equals(data.includeSimulatedHotspots())));
        verify(prescriptions,never()).confirmAutomaticSpray(anyLong(),anyLong());
    }

    @Test
    void goodWindowRechecksAndConfirmsRealSpray() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.pestInfo(FIELD,3)).thenReturn(new AgentAutonomyStore.PestInfo("叶斑病","high",false));
        when(weather.sprayWindow(FIELD)).thenReturn(new FieldWeather.SprayWindow("potential",3d,0d,0d,List.of()));
        when(prescriptions.confirmAutomaticSpray(FIELD,52)).thenReturn(true);
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.PEST_DETECTION,3));
        verify(store,timeout(3000)).annotate(eq(1L),eq("AUTO_EXECUTED"),anyString(),contains("下发"),any());
        verify(weather,times(2)).sprayWindow(FIELD);
    }

    @Test
    void hardwareAndRecoverySkipIrrigation() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        var fault=new AgentAutonomyStore.AlertInfo("offline",null,"离线",8,"active",false);
        when(store.alertInfo(FIELD,7)).thenReturn(fault);
        when(store.alertInfo(FIELD,8)).thenReturn(new AgentAutonomyStore.AlertInfo(
                "metric_threshold","soil_moisture_vwc_pct","缺水",8,"active",true));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.IOT_ALERT,7));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.IOT_ALERT,8));
        verify(notifier,timeout(3000).times(2)).broadcast(any());
        verify(store).maintenance(fault);
        verify(store).handleAlert(eq(FIELD),eq(7L),eq(false),contains("维护"));
        verify(store).handleAlert(eq(FIELD),eq(8L),eq(true),contains("消警"));
        verifyNoInteractions(actions,proposals);
    }

    @Test
    void stressedFlightCreatesLinkedMap() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        when(store.latestStress(FIELD,5)).thenReturn(new BigDecimal("15"));
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.NDVI_READY,5));
        verify(notifier,timeout(3000)).broadcast(argThat(b->"NDVI_READY".equals(b.kind()) && b.entityId()==52));
        verify(prescriptions).createInternal(argThat(data->data.flightId()==5 && "fertilize".equals(data.mapType())));
    }

    @Test
    void sprayGuardCannotBypassBlockOrWeatherWarning() {
        var rules=json.createArrayNode();
        rules.addObject().put("level","warn").put("code","pesticide_label");
        org.junit.jupiter.api.Assertions.assertTrue(PrescriptionService.automaticSprayAllowed(rules));
        rules.addObject().put("level","block").put("code","wind");
        org.junit.jupiter.api.Assertions.assertFalse(PrescriptionService.automaticSprayAllowed(rules));
        rules.remove(1);
        rules.addObject().put("level","warn").put("code","weather_unavailable");
        org.junit.jupiter.api.Assertions.assertFalse(PrescriptionService.automaticSprayAllowed(rules));
    }

    @Test
    void recoveryByAlertEngineBroadcastsWithoutRepeatingOperation() {
        mode(AgentAutonomyService.Mode.GUARDED_AUTO);
        service.onSignal(new AgentAutonomyService.Signal(FIELD,AgentAutonomyService.EventKind.IOT_RECOVERED,7));
        verify(notifier,timeout(3000)).broadcast(argThat(b->b.entityId()==7 && b.summary().contains("已自动消警")));
        verify(store,never()).handleAlert(anyLong(),anyLong(),anyBoolean(),anyString());
        verifyNoInteractions(actions,proposals);
    }

    @Test
    void broadcastsReachGlobalAndFieldTopics() {
        var socket=mock(org.springframework.messaging.simp.SimpMessagingTemplate.class);
        var sender=new AgentAutonomyNotifier(socket,"","");
        var broadcast=new AgentAutonomyNotifier.Broadcast(2,FIELD,"东田","IOT_ALERT","AUTO_EXECUTED",
                "设备维护","已安排维护","#/patrol/devices?deviceId=8",7L,"2026-07-15T08:00:00+08:00");
        sender.broadcast(broadcast);
        verify(socket).convertAndSend("/topic/agent/autonomy",broadcast);
        verify(socket).convertAndSend("/topic/agent/field/"+FIELD+"/autonomy",broadcast);
        sender.stop();
    }

    private void mode(AgentAutonomyService.Mode mode) {
        when(store.policy(FIELD)).thenReturn(new AgentAutonomyService.Policy(mode,true,true,true,true,
                new BigDecimal("0.25"),BigDecimal.valueOf(500)));
    }
}
