package com.peanut.module.irrigation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.field.FieldWeather;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import com.peanut.module.patrol.PatrolMqtt;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@EnabledIfEnvironmentVariable(named="PEANUT_TEST_IRRIGATION",matches="true")
@SpringBootTest(properties={"jwt.secret=","auth.bootstrap-admin-password=","iot.alerts.scan-ms=3600000",
        "patrol.offline.scan-ms=3600000","influxdb.url=http://127.0.0.1:9","spring.rabbitmq.listener.simple.auto-startup=false",
        "irrigation.scheduled-scan-ms=3600000","irrigation.sensor-scan-ms=3600000"})
@AutoConfigureMockMvc
class IrrigationPostgisTest {
    @Autowired MockMvc http;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired IrrigationDeviceService devices;
    @Autowired IrrigationStatusService status;
    @Autowired IrrigationCommands commands;
    @Autowired IrrigationMqtt receiver;
    @Autowired IrrigationAutoTriggerJob job;
    @Autowired IrrigationTaskCatalog tasks;
    @Autowired IrrigationCompletion completion;
    @MockBean PatrolMqtt mqtt;
    @MockBean FieldWeather weather;
    long field;
    final MockHttpServletRequest local = new MockHttpServletRequest();

    @BeforeEach
    void setup() {
        field = newField();
        when(weather.current(field)).thenReturn(new FieldWeather.Observation("air_temp_c",24,
                "fixture",Instant.now(),"晴",null));
        when(weather.stationWeather(field)).thenReturn(new FieldWeather.StationWeather(null,0d));
        when(weather.maxPrecipitationProbability48h(field)).thenReturn(30d);
    }

    @Test
    void registersUpdatesRetiresAndAuthenticatesIndependently() throws Exception {
        String sn = "real-" + UUID.randomUUID();
        var registration = register(sn);
        assertThat(registration.path("online").asBoolean()).isFalse();
        long id = registration.path("id").asLong();
        var credentials = registration.path("mqttCredentials");
        assertThat(devices.authenticate(sn,credentials.path("clientId").asText(),credentials.path("password").asText())).isTrue();
        assertThat(devices.authenticate(sn,credentials.path("clientId").asText(),"incorrect")).isFalse();
        assertThat(db.queryForObject("SELECT count(*) FROM patrol_device WHERE device_sn=?",Long.class,sn)).isZero();
        long other = newField();
        http.perform(put("/api/irrigation/devices/{id}",id).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("deviceName","南区控制器","fieldId",other,"zoneCount",2,
                                "zoneNames",List.of("东","西"),"status","maintenance"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fieldId").value(other))
                .andExpect(jsonPath("$.data.zoneNames[1]").value("西"));
        http.perform(get("/api/irrigation/devices").param("fieldId",String.valueOf(field)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        http.perform(delete("/api/irrigation/devices/{id}",id)).andExpect(status().isOk());
        http.perform(get("/api/irrigation/devices/{id}/status",id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("retired")).andExpect(jsonPath("$.data.retiredAt").isNotEmpty());
        assertThat(devices.authenticate(sn,credentials.path("clientId").asText(),credentials.path("password").asText())).isFalse();
        assertThat(db.queryForObject("SELECT actor FROM irrigation_event_log WHERE device_id=? AND event_type='device_retired'",
                String.class,id)).isEqualTo("local-admin");
    }

    @Test
    void disconnectsDevicesAfterNinetySecondsAndAcceptsNewHeartbeat() throws Exception {
        var old = register("old-" + UUID.randomUUID());
        var fresh = register("fresh-" + UUID.randomUUID());
        long oldId = old.path("id").asLong(), freshId = fresh.path("id").asLong();
        db.update("UPDATE irrigation_device SET online=true,last_seen_at=now()-interval '91 seconds' WHERE id=?",oldId);
        db.update("UPDATE irrigation_device SET online=true,last_seen_at=now()-interval '89 seconds' WHERE id=?",freshId);
        status.expireOffline();
        assertThat(devices.find(oldId,false).online()).isFalse();
        assertThat(devices.find(freshId,false).online()).isTrue();
        receiver.receive(new PatrolMqtt.IrrigationReceipt(old.path("deviceSn").asText(), json.createObjectNode()
                .put("phase","idle").put("timestamp",Instant.now().toString())));
        assertThat(devices.find(oldId,false).online()).isTrue();
    }

    @Test
    void validatesGuardsSendsCommandsAndRejectsOutOfOrderAndCrossDeviceReceipts() throws Exception {
        String sn = "real-" + UUID.randomUUID();
        long id = register(sn).path("id").asLong();
        assertThat(status.onStatusReceived(sn,receipt(null,"idle",null,null,null,false,Instant.now()),false)).isTrue();
        var plan = new IrrigationCommands.Start(List.of(1),32,"water_only",null,null,null,false);
        when(weather.current(field)).thenReturn(new FieldWeather.Observation("air_temp_c",-1.2,
                "fixture",Instant.now(),"雪",null));
        assertThatThrownBy(() -> commands.start(local,id,plan)).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
        verify(mqtt,never()).publishIrrigation(any(),any());
        when(weather.current(field)).thenReturn(new FieldWeather.Observation("air_temp_c",24,
                "fixture",Instant.now(),"晴",null));
        long task = commands.start(local,id,plan);
        verify(mqtt).publishIrrigation(eq(sn),argThat(packet->packet.path("taskId").asLong()==task
                && packet.path("action").asText().equals("start") && packet.path("flushProfile").path("fertPct").asInt()==70));
        Instant time = Instant.now();
        var running = receipt(task,"running","pending",40,new BigDecimal("0.85"),true,time);
        assertThat(status.onStatusReceived(sn,running,true)).isFalse();
        assertThat(status.onStatusReceived(sn,running,false)).isTrue();
        assertThat(status.onStatusReceived(sn,receipt(task,"running","pending",20,BigDecimal.ZERO,true,time.plusMillis(1)),false)).isFalse();
        var other = register("other-"+UUID.randomUUID()).path("deviceSn").asText();
        assertThat(status.onStatusReceived(other,running,false)).isFalse();
        var complete = receipt(task,"idle","done",100,new BigDecimal("1.92"),false,time.plusMillis(2));
        receiver.receive(new PatrolMqtt.IrrigationReceipt(sn,json.valueToTree(complete)));
        assertThat(taskStatus(task)).isEqualTo("done");
        assertThat(db.queryForObject("SELECT actual_water_m3 FROM irrigation_task WHERE id=?",BigDecimal.class,task))
                .isEqualByComparingTo("1.92");
        assertThat(devices.find(id,false).lastStatus().path("taskStatus").asText()).isEqualTo("done");
        assertThat(status.onStatusReceived(sn,complete,false)).isFalse();
        assertThat(status.onStatusReceived(sn,running,false)).isFalse();
    }

    @Test
    void simulatedValvesAndFertigationGoThroughTheSameStateMachineAndCanEmergencyStop() throws Exception {
        long id = demo();
        assertThat(demo()).isEqualTo(id);
        await(() -> devices.find(id,false).online(),3000);
        commands.valve(local,id,new IrrigationProtocol.ValveChange(1,true),10,false);
        await(() -> devices.find(id,false).valvesOpen(),1000);
        assertThat(devices.find(id,false).lastStatus().path("totalFlowLmin").decimalValue()).isPositive();
        commands.valve(local,id,new IrrigationProtocol.ValveChange(1,false),null,false);
        await(() -> !devices.find(id,false).valvesOpen(),1000);
        var fertilizer = new IrrigationProtocol.Fertilizer(new BigDecimal("0.2"),null,null,null,new BigDecimal("0.1"));
        var plan = new IrrigationCommands.Start(List.of(1,2),30,"fertigation",new BigDecimal("3.6"),fertilizer,null,false);
        long cancelled = commands.start(local,id,plan);
        await(() -> "pre_flush".equals(devices.find(id,false).currentPhase()),2500);
        commands.control(local,id,"pause");
        await(() -> "paused".equals(taskStatus(cancelled)),1000);
        commands.control(local,id,"emergency_stop");
        await(() -> "cancelled".equals(taskStatus(cancelled)),1000);
        assertThat(devices.find(id,false).valvesOpen()).isFalse();
        long finished = commands.start(local,id,plan);
        await(() -> "done".equals(taskStatus(finished)),16000);
        assertThat(db.queryForList("""
                SELECT payload->>'phase' FROM irrigation_event_log WHERE task_id=? AND event_type IN ('task_running','task_done')
                ORDER BY id
                """,String.class,finished)).containsExactly("pre_flush","fertigating","post_flush","done");
        assertThat(db.queryForObject("SELECT actual_water_m3 FROM irrigation_task WHERE id=?",BigDecimal.class,finished))
                .isEqualByComparingTo("3.60");
        assertThat(devices.find(id,false).valvesOpen()).isFalse();
        verify(mqtt,never()).publishIrrigation(anyString(),any());
    }


    @Test
    void taskApiChecksConflictOverridesAndPersistsCalculatedWater() throws Exception {
        var device=onlineController();
        long id=device.path("id").asLong();
        var body=taskBody(id);
        when(weather.current(field)).thenReturn(new FieldWeather.Observation("air_temp_c",0,
                "fixture",Instant.now(),"阴",null));
        createTask(body).andExpect(status().isConflict());
        body.put("overrideBlockReason","现场确认后由管理员复核");
        http.perform(post("/api/irrigation/tasks").with(r->{
            r.setAttribute(AuthHttp.class.getName()+".user",new AuthService.User(2,"operator","OPERATOR",List.of(field)));
            return r;
        }).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andExpect(status().isConflict());
        when(weather.maxPrecipitationProbability48h(field)).thenReturn(70d);
        createTask(body).andExpect(status().isBadRequest());
        body.put("acknowledgeWarnings",true);
        long task=json.readTree(createTask(body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.waterAmountM3").value(1.8)).andReturn().getResponse().getContentAsByteArray())
                .path("data").path("id").asLong();
        assertThat(db.queryForObject("SELECT payload->>'overrideBlockReason' FROM irrigation_event_log WHERE task_id=? AND event_type='task_reviewed'",
                String.class,task)).isEqualTo("现场确认后由管理员复核");
        assertThat(status.onStatusReceived(device.path("deviceSn").asText(),receipt(task,"running","pending",12,new BigDecimal("0.11"),true,Instant.now()),false)).isTrue();
        createTask(body).andExpect(status().isConflict());
        http.perform(post("/api/irrigation/tasks/{id}/cancel",task)).andExpect(status().isOk());
        verify(mqtt).publishIrrigation(eq(device.path("deviceSn").asText()),argThat(p->p.path("action").asText().equals("stop")));
        verify(mqtt,times(1)).publishIrrigation(eq(device.path("deviceSn").asText()),argThat(p->p.path("action").asText().equals("start")));
        http.perform(get("/api/irrigation/tasks").param("fieldId",String.valueOf(field)).param("status","running"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].progressPct").value(12));
        http.perform(get("/api/irrigation/tasks").param("fieldId",String.valueOf(field)).param("status",""))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1));
    }

    @Test
    void scheduleRunsOnceOrCancelsForForecastRainAndManualValveDefaultsToFifteenMinutes() throws Exception {
        var device=onlineController();
        long id=device.path("id").asLong();
        var body=taskBody(id).put("triggerType","scheduled").put("scheduledAt",Instant.now().plusSeconds(300).toString());
        long rainTask=json.readTree(createTask(body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray())
                .path("data").path("id").asLong();
        verify(mqtt,never()).publishIrrigation(any(),any());
        db.update("UPDATE irrigation_task SET scheduled_at=now()-interval '1 minute' WHERE id=?",rainTask);
        when(weather.maxPrecipitationProbability48h(field)).thenReturn(65d);
        job.dispatchDue();
        assertThat(tasks.require(rainTask).status()).isEqualTo("cancelled");
        verify(mqtt,never()).publishIrrigation(any(),any());
        assertThat(db.queryForObject("SELECT (payload->>'savedWaterM3')::numeric FROM irrigation_event_log WHERE task_id=? AND event_type='rain_skip'",
                BigDecimal.class,rainTask)).isEqualByComparingTo("1.80");
        http.perform(post("/api/irrigation/devices/{id}/control",id).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("action","open_valve","zoneIds",List.of(1),"acknowledgeWarnings",true))))
                .andExpect(status().isOk());
        verify(mqtt).publishIrrigation(eq(device.path("deviceSn").asText()),
                argThat(p->p.path("action").asText().equals("valve_control") && p.path("durationMin").asInt()==15));
        when(weather.maxPrecipitationProbability48h(field)).thenReturn(20d);
        long next=json.readTree(createTask(body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray())
                .path("data").path("id").asLong();
        db.update("UPDATE irrigation_task SET scheduled_at=now()-interval '1 minute' WHERE id=?",next);
        job.dispatchDue();
        job.dispatchDue();
        verify(mqtt,times(1)).publishIrrigation(eq(device.path("deviceSn").asText()),
                argThat(p->p.path("action").asText().equals("start") && p.path("taskId").asLong()==next));
    }

    @Test
    void contextAndConversionUseCompatibleWaterAndSafelySplitConcentratedFormula() throws Exception {
        onlineController();
        soilReading(Instant.now().minusSeconds(60));
        long prescription=prescription();
        http.perform(get("/api/irrigation/context").param("fieldId",String.valueOf(field)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.moisture.vwcPct").value(12.0))
                .andExpect(jsonPath("$.data.moisture.relativeFcPct").value(40.0))
                .andExpect(jsonPath("$.data.moisture.fresh").value(true))
                .andExpect(jsonPath("$.data.latestPrescription.id").value(prescription));
        var response=http.perform(get("/api/irrigation/from-prescription/{id}",prescription)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("fertigation")).andReturn().getResponse().getContentAsByteArray();
        var result=json.readTree(response).path("data");
        assertThat(result.path("applicationCount").asInt()).isGreaterThan(1);
        assertThat(result.path("fertilizer").path("concentrationPct").decimalValue()).isLessThanOrEqualTo(new BigDecimal("0.4"));
        assertThat(result.path("fertilizer").path("nKg").decimalValue()).isPositive().isLessThan(new BigDecimal("50"));
        assertThat(result.path("durationMin").asInt()).isLessThanOrEqualTo(180);
        assertThat(result.path("advisory").asText()).contains("水溶性磷肥","产品标签");
    }

    @Test
    void sensorAutomationSkipsStaleAndRainAndFusesIdempotentCompletionIntoLedger() throws Exception {
        var device=onlineController();
        long id=device.path("id").asLong();
        http.perform(put("/api/irrigation/fields/{id}/policy",field).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("autoIrrigationEnabled",true,"autoIrrigationRainSkip",true,
                                "irrigationThresholdPct",55,"defaultIrrigationDurationMin",30,"defaultIrrigationDeviceId",id))))
                .andExpect(status().isOk());
        long probe=soilReading(Instant.now().minusSeconds(1900));
        job.scanSensors();
        assertThat(db.queryForObject("SELECT count(*) FROM irrigation_event_log WHERE field_id=? AND event_type='sensor_data_skip'",Long.class,field))
                .isEqualTo(1);
        verify(mqtt,never()).publishIrrigation(any(),any());
        db.update("""
                UPDATE patrol_device SET latest_metrics=jsonb_set(latest_metrics,'{soil_moisture_vwc_pct,timestamp}',to_jsonb(CAST(? AS text))) WHERE id=?
                """,Instant.now().minusSeconds(60).toString(),probe);
        when(weather.maxPrecipitationProbability48h(field)).thenReturn(75d);
        job.scanSensors();
        job.scanSensors();
        assertThat(db.queryForObject("SELECT count(*) FROM irrigation_event_log WHERE field_id=? AND event_type='rain_skip'",Long.class,field))
                .isEqualTo(1);
        verify(mqtt,never()).publishIrrigation(any(),any());
        when(weather.maxPrecipitationProbability48h(field)).thenReturn(20d);
        job.scanSensors();
        long task=db.queryForObject("SELECT id FROM irrigation_task WHERE field_id=? AND trigger_type='sensor'",Long.class,field);
        var done=receipt(task,"idle","done",100,new BigDecimal("1.75"),false,Instant.now());
        assertThat(status.onStatusReceived(device.path("deviceSn").asText(),done,false)).isTrue();
        assertThat(status.onStatusReceived(device.path("deviceSn").asText(),done,false)).isFalse();
        completion.write(task);
        assertThat(tasks.require(task).farmEventId()).isNotNull();
        assertThat(db.queryForObject("SELECT count(*) FROM farm_event WHERE field_id=? AND event_type='irrigate'",Long.class,field)).isEqualTo(1);
        job.scanSensors();
        assertThat(db.queryForObject("SELECT count(*) FROM irrigation_task WHERE field_id=? AND trigger_type='sensor'",Long.class,field)).isEqualTo(1);
        verify(mqtt,times(1)).publishIrrigation(eq(device.path("deviceSn").asText()),argThat(p->p.path("taskId").asLong()==task));
        long fertilizer=prescription();
        db.update("UPDATE prescription_map SET status='executed',executed_at=now()-interval '1 hour' WHERE id=?",fertilizer);
        http.perform(get("/api/prescriptions/ledger").param("fieldId",String.valueOf(field))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kpis.executedCount").value(1))
                .andExpect(jsonPath("$.data.kpis.irrigationExecutedCount").value(1))
                .andExpect(jsonPath("$.data.kpis.totalWaterM3").value(1.75))
                .andExpect(jsonPath("$.data.kpis.rainSkipCount").value(1))
                .andExpect(jsonPath("$.data.kpis.rainSkipSavedWaterM3").value(1.8))
                .andExpect(jsonPath("$.data.timeline[0].mapType").value("irrigation"))
                .andExpect(jsonPath("$.data.timeline[0].farmEvent.unit").value("m³"))
                .andExpect(jsonPath("$.data.timeline[1].mapType").value("fertilize"))
                .andExpect(jsonPath("$.data.byField[0].irrigationExecutedCount").value(1))
                .andExpect(jsonPath("$.data.byField[0].totalWaterM3").value(1.75));
        http.perform(get("/api/prescriptions/ledger").param("fieldId",String.valueOf(field)).param("mapType","irrigation"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.byField[0].fieldId").value(field))
                .andExpect(jsonPath("$.data.byField[0].executedCount").value(0))
                .andExpect(jsonPath("$.data.byField[0].irrigationExecutedCount").value(1))
                .andExpect(jsonPath("$.data.byField[0].totalWaterM3").value(1.75));
        db.update("UPDATE field SET auto_irrigation_enabled=false WHERE id=?",field);
    }

    private org.springframework.test.web.servlet.ResultActions createTask(JsonNode body) throws Exception {
        return http.perform(post("/api/irrigation/tasks").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)));
    }

    private com.fasterxml.jackson.databind.node.ObjectNode taskBody(long deviceId) {
        var body=json.createObjectNode().put("fieldId",field).put("deviceId",deviceId).put("durationMin",30)
                .put("triggerType","manual").put("mode","water_only");
        body.putArray("zoneIds").add(1);
        return body;
    }

    private JsonNode onlineController() throws Exception {
        var device=register("online-"+UUID.randomUUID());
        assertThat(status.onStatusReceived(device.path("deviceSn").asText(),receipt(null,"idle",null,null,null,false,Instant.now()),false)).isTrue();
        return device;
    }

    private long soilReading(Instant time) throws Exception {
        var reading=json.createObjectNode();
        reading.putObject("soil_moisture_vwc_pct").put("value",12).put("quality","good").put("timestamp",time.toString());
        db.update("UPDATE field SET field_capacity_vwc=30 WHERE id=?",field);
        return db.queryForObject("""
                INSERT INTO patrol_device(field_id,device_type,device_sn,device_name,access_mode,status,latest_metrics)
                VALUES (?,'sensor',?,'墒情实测测试','real','active',CAST(? AS jsonb)) RETURNING id
                """,Long.class,field,"probe-"+UUID.randomUUID(),json.writeValueAsString(reading));
    }

    private long prescription() {
        return db.queryForObject("""
                INSERT INTO prescription_map(field_id,map_type,zones,summary,status)
                VALUES (?,'fertilize','{}','{"total_area_mu":40,"total_n_kg":50,"total_p2o5_kg":5,"total_k2o_kg":5,"total_cao_kg":5}','draft')
                RETURNING id
                """,Long.class,field);
    }

    private JsonNode register(String sn) throws Exception {
        return json.readTree(http.perform(post("/api/irrigation/devices").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("fieldId",field,"deviceSn",sn,"deviceName","测试水肥机","zoneCount",1))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    private long demo() throws Exception {
        return json.readTree(http.perform(post("/api/irrigation/devices/demo").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("fieldId",field))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.zoneCount").value(4))
                .andReturn().getResponse().getContentAsByteArray()).path("data").path("id").asLong();
    }

    private long newField() {
        return db.queryForObject("""
                INSERT INTO field(name,geometry,area_mu,soil_type,variety,sow_date,calibrated_growth_stage,calibrated_stage_at)
                VALUES('水肥试验田',ST_MakeEnvelope(116,34,116.01,34.01,4326),20,'壤土','花育25号',
                    (now() AT TIME ZONE 'Asia/Shanghai')::date-36,'花针期',(now() AT TIME ZONE 'Asia/Shanghai')::date)
                RETURNING id
                """,Long.class);
    }

    private IrrigationProtocol.Receipt receipt(Long task, String phase, String stage, Integer progress, BigDecimal water,
                                               boolean open, Instant time) {
        return new IrrigationProtocol.Receipt(task,phase,stage,progress,
                List.of(new IrrigationProtocol.Valve(1,null,open,open ? BigDecimal.TEN : BigDecimal.ZERO)),
                water,BigDecimal.valueOf(540),new BigDecimal("6.8"),BigDecimal.valueOf(120),time,null,null);
    }

    private String taskStatus(long task) {
        return db.queryForObject("SELECT status FROM irrigation_task WHERE id=?",String.class,task);
    }

    private static void await(BooleanSupplier ready, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(40);
        assertThat(ready.getAsBoolean()).as("state reached within %s ms",timeoutMs).isTrue();
    }
}
