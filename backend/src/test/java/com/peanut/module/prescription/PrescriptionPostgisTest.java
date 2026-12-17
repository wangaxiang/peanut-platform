package com.peanut.module.prescription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import com.peanut.module.field.FieldWeather;
import com.peanut.module.patrol.PatrolMqtt;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@EnabledIfEnvironmentVariable(named="SPRING_DATASOURCE_URL",matches=".+/peanut_prescription_integration$")
@SpringBootTest(properties={"jwt.secret=","auth.bootstrap-admin-password=","iot.alerts.scan-ms=3600000",
        "patrol.offline.scan-ms=3600000","influxdb.url=http://127.0.0.1:9"})
@AutoConfigureMockMvc
class PrescriptionPostgisTest {
    @Autowired MockMvc http;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PrescriptionExecution execution;
    @MockBean PrescriptionEngine engine;
    @MockBean PrescriptionExecutionWorker worker;
    @MockBean PatrolMqtt mqtt;
    @MockBean FieldWeather weather;
    long field;

    @BeforeEach
    void setup() {
        field=db.queryForObject("""
                INSERT INTO field(name,geometry,area_mu,soil_type,variety,sow_date,calibrated_growth_stage,calibrated_stage_at)
                VALUES('试验田',ST_MakeEnvelope(116,34,116.01,34.01,4326),20,'壤土','花育25号',
                    (now() AT TIME ZONE 'Asia/Shanghai')::date-36,'花针期',(now() AT TIME ZONE 'Asia/Shanghai')::date)
                RETURNING id
                """,Long.class);
        when(weather.stationWeather(field)).thenReturn(new FieldWeather.StationWeather(1.8,0.0));
        when(engine.calculationInput(any())).thenAnswer(invocation->json.createObjectNode());
        when(engine.generate(any())).thenAnswer(invocation->generated());
        doAnswer(invocation->{
            ObjectNode row=invocation.getArgument(0);
            var props=row.path("zones").path("features").get(0).path("properties");
            ((ObjectNode)row.path("summary")).put("total_dose",props.path("dose_per_mu").asDouble()*props.path("area_mu").asDouble());
            return null;
        }).when(engine).recalculate(any());
    }

    @Test
    void createsPrescriptionWithoutLoginAndAuditsLocalAdmin() throws Exception {
        http.perform(post("/api/prescriptions").contentType(MediaType.APPLICATION_JSON).content(createPayload()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("draft"))
                .andExpect(jsonPath("$.data.executionLogs[0].actor").value("local-admin"));
    }

    @Test
    void passesPrecipitationForecastToAiAndRechecksFreezingBeforeConfirmation() throws Exception {
        when(weather.maxPrecipitationProbability48h(field)).thenReturn(75d);
        when(weather.current(field)).thenReturn(new FieldWeather.Observation("air_temp_c",8d,
                "fixture",java.time.Instant.now(),"阴",null));
        var draft=create();
        assertThat(draft.path("guardrails").toString()).contains("low_temp","rain_forecast_48h");
        verify(engine).generate(argThat(input->input.path("weather").path("forecast_max_rain_prob_48h_pct").asDouble()==75));
        when(weather.current(field)).thenReturn(new FieldWeather.Observation("air_temp_c",-1.4d,
                "fixture",java.time.Instant.now(),"雪",null));
        http.perform(auth(post("/api/prescriptions/{id}/confirm",draft.path("id").asLong()),"OPERATOR")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"executionMode\":\"manual_record\",\"acknowledgeWarnings\":true}"))
                .andExpect(status().isConflict());
    }

    @Test
    void aggregatesContextAndEnforcesViewerAndFieldScope() throws Exception {
        long task=db.queryForObject("INSERT INTO patrol_task(field_id) VALUES (?) RETURNING id",Long.class,field);
        for (int i=0;i<6;i++) db.update("""
                INSERT INTO patrol_flight(field_id,task_id,status,ndvi_image_path) VALUES (?,?,'done',?)
                """,field,task,"ndvi/"+i+".tif");
        db.update("""
                INSERT INTO patrol_device(field_id,device_type,device_sn,device_name,longitude,latitude,latest_metrics)
                VALUES (?,'sensor',?,'土壤点',116.005,34.005,jsonb_build_object(
                    'soil_n_mg_kg',jsonb_build_object('value',80,'source','real','quality','good','timestamp',now())))
                """,field,"Sensor-"+field);
        addDevice(false);
        db.update("""
                INSERT INTO pest_detection(field_id,source,image_url,detections,location_lat,location_lng,location_source)
                VALUES (?,'manual_upload','photo.jpg','[{"name":"叶斑病"}]',34.005,116.005,'manual_pick')
                """,field);
        db.update("INSERT INTO farm_event(field_id,event_type,event_date) VALUES (?,'fertilize',current_date)",field);
        http.perform(auth(get("/api/prescriptions/context").param("fieldId",Long.toString(field)),"VIEWER"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.field.growthStage").value("花针期"))
                .andExpect(jsonPath("$.data.flights.length()").value(5))
                .andExpect(jsonPath("$.data.flights[0].ndviImagePath").value("ndvi/5.tif"))
                .andExpect(jsonPath("$.data.soilPoints[0].source").value("real"))
                .andExpect(jsonPath("$.data.soilPoints[0].soilNMgKg.timestamp").exists())
                .andExpect(jsonPath("$.data.pest.recommended.code").value("leaf_spot"))
                .andExpect(jsonPath("$.data.pest.hotspots[0].lng").value(116.005))
                .andExpect(jsonPath("$.data.history[0].mapType").value("fertilize"))
                .andExpect(jsonPath("$.data.weather.wind_speed_m_s").value(1.8))
                .andExpect(jsonPath("$.data.devices[0].capabilities.prescription_spray").value(true));
        create();
        verify(engine).generate(argThat(payload->payload.path("pest_hotspots").path(0).size()==2
                && payload.path("pest_hotspots").path(0).path("lng").asDouble()==116.005));
        http.perform(auth(post("/api/prescriptions"),"VIEWER").contentType(MediaType.APPLICATION_JSON)
                .content(createPayload())).andExpect(status().isForbidden());
        http.perform(auth(get("/api/prescriptions/context").param("fieldId",Long.toString(field+100000)),"VIEWER"))
                .andExpect(status().isForbidden());
    }

    @Test
    void preservesServerGeometryAndOriginalRatesAndRejectsNonDraftEdits() throws Exception {
        var draft=create();
        long id=draft.path("id").longValue();
        var zones=(ObjectNode)draft.path("zones").deepCopy();
        ((ObjectNode)zones.path("features").get(0).path("properties")).put("area_mu",5000).put("dose_per_mu",25);
        String edit=json.createObjectNode().put("title","自测编辑").set("zones",zones).toString();
        http.perform(auth(put("/api/prescriptions/{id}/zones",id),"OPERATOR").contentType(MediaType.APPLICATION_JSON).content(edit))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.summary.total_dose").value(250))
                .andExpect(jsonPath("$.data.originalZones.features[0].properties.dose_per_mu").value(10));
        http.perform(auth(post("/api/prescriptions/{id}/reset-zones",id),"OPERATOR"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.summary.total_dose").value(100));
        http.perform(auth(get("/api/prescriptions"),"VIEWER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].zones").doesNotExist());
        http.perform(confirm(id,"OPERATOR","manual_record",null,true,null)).andExpect(status().isOk());
        http.perform(auth(put("/api/prescriptions/{id}/zones",id),"OPERATOR").contentType(MediaType.APPLICATION_JSON).content(edit))
                .andExpect(status().isConflict());
        var complete=auth(post("/api/prescriptions/{id}/complete",id),"OPERATOR").contentType(MediaType.APPLICATION_JSON)
                .content("{\"actualAmount\":80,\"operator\":\"班组\"}");
        http.perform(complete).andExpect(status().isOk()).andExpect(jsonPath("$.data.farmEventId").isNumber());
        http.perform(complete).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("executed"));
        assertThat(farmCount()).isEqualTo(1);
    }

    @Test
    void warnsAboutRotationAndRepeatedWorkAndAuditsAdminException() throws Exception {
        db.update("""
                INSERT INTO prescription_map(field_id,map_type,zones,status,chemical_name,executed_at)
                VALUES (?,'spray','{}','executed','80%代森锰锌可湿性粉剂',now()-interval '2 days')
                """,field);
        var draft=create();
        long id=draft.path("id").longValue();
        assertThat(draft.path("guardrails").findValuesAsText("code")).contains("rotation","duplicate_operation");
        http.perform(confirm(id,"OPERATOR","offline_export",null,false,null)).andExpect(status().isBadRequest());
        when(weather.stationWeather(field)).thenReturn(new FieldWeather.StationWeather(5.0,2.0));
        http.perform(confirm(id,"OPERATOR","offline_export",null,true,"现场复核")).andExpect(status().isConflict());
        http.perform(confirm(id,"ADMIN","offline_export",null,true,"  ")).andExpect(status().isConflict());
        http.perform(confirm(id,"ADMIN","offline_export",null,true,"现场负责人特批")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.executionLogs[-1].payload.overrideBlockReason").value("现场负责人特批"));
    }

    @Test
    void mqttReceiptsAreScopedMonotonicAndIdempotentAndFeedTheLedger() throws Exception {
        long device=addDevice(false);
        long id=create().path("id").longValue();
        http.perform(confirm(id,"OPERATOR","mqtt_device",device,true,null)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("confirmed"));
        execution.dispatch(id);
        verify(mqtt).publishPrescription(eq("Applicator-"+field),argThat(command->command.path("prescriptionId").asLong()==id));
        execution.receive(receipt("wrong-serial",id,"executed",100));
        assertThat(statusOf(id)).isEqualTo("confirmed");
        execution.receive(receipt("Applicator-"+field,id,"accepted",25));
        execution.receive(receipt("Applicator-"+field,id,"executing",65));
        execution.receive(receipt("Applicator-"+field,id,"accepted",10));
        assertThat(statusOf(id)).isEqualTo("executing");
        assertThat(db.queryForObject("SELECT execution_progress FROM prescription_map WHERE id=?",Integer.class,id)).isEqualTo(65);
        execution.receive(receipt("Applicator-"+field,id,"executed",100));
        execution.receive(receipt("Applicator-"+field,id,"executed",100));
        assertThat(statusOf(id)).isEqualTo("executed");
        assertThat(farmCount()).isEqualTo(1);
        db.update("UPDATE prescription_map SET executed_at=now()-interval '7 days' WHERE id=?",id);
        http.perform(auth(get("/api/prescriptions/ledger"),"VIEWER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kpis.executedCount").value(1))
                .andExpect(jsonPath("$.data.kpis.areaMu").value(8))
                .andExpect(jsonPath("$.data.kpis.averagePesticideSavingPct").value(25))
                .andExpect(jsonPath("$.data.kpis.estimatedSavingYuan").value(50))
                .andExpect(jsonPath("$.data.kpis.pendingEfficacyReviewCount").value(1))
                .andExpect(jsonPath("$.data.timeline[0].farmEvent.eventType").value("spray"))
                .andExpect(jsonPath("$.data.byField[0].executedCount").value(1));
    }

    @Test
    void simulatedWorkAdvancesThroughProgressAndLabelsRecordedEvent() throws Exception {
        long device=demoDevice("spray");
        db.update("UPDATE patrol_device SET online=false WHERE id=?",device);
        assertThat(demoDevice("spray")).isEqualTo(device);
        assertThat(demoDevice("fertilize")).isNotEqualTo(device);
        long id=create().path("id").longValue();
        http.perform(confirm(id,"OPERATOR","mqtt_device",device,true,null)).andExpect(status().isOk());
        for (int seconds:List.of(2,5,8)) {
            db.update("UPDATE prescription_map SET confirmed_at=now()-make_interval(secs=>?) WHERE id=?",seconds,id);
            execution.dispatch(id);
        }
        assertThat(db.queryForList("""
                SELECT (payload->>'progress')::int FROM prescription_execution_log
                WHERE prescription_id=? AND event_type IN ('accepted','executing') ORDER BY id
                """,Integer.class,id)).containsExactly(25,65);
        assertThat(statusOf(id)).isEqualTo("executed");
        assertThat(db.queryForObject("SELECT remark FROM farm_event WHERE field_id=?",String.class,field)).startsWith("【模拟执行】");
        verify(mqtt,never()).publishPrescription(anyString(),any());
    }

    private PatrolMqtt.PrescriptionReceipt receipt(String serial,long id,String status,int progress) {
        var node=json.createObjectNode().put("prescriptionId",id).put("status",status).put("progress",progress);
        node.putObject("actualSummary").put("actualAmount",85).put("coverageMu",8);
        return new PatrolMqtt.PrescriptionReceipt(serial,node);
    }

    private long addDevice(boolean sim) {
        return db.queryForObject("""
                INSERT INTO patrol_device(field_id,device_type,device_sn,device_name,online,access_mode,protocol,last_seen_at)
                VALUES (?,'sprayer_drone',?,'作业机',true,?,?,now()) RETURNING id
                """,Long.class,field,"Applicator-"+field,sim?"simulated":"real",sim?"simulator":"mqtt");
    }

    private long farmCount() {
        return db.queryForObject("SELECT count(*) FROM farm_event WHERE field_id=?",Long.class,field);
    }

    private String statusOf(long id) {
        return db.queryForObject("SELECT status FROM prescription_map WHERE id=?",String.class,id);
    }

    private long demoDevice(String type) throws Exception {
        var body=json.createObjectNode().put("fieldId",field).put("mapType",type);
        var result=http.perform(auth(post("/api/prescriptions/demo-device"),"OPERATOR")
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk()).andReturn();
        var device=json.readTree(result.getResponse().getContentAsByteArray()).path("data");
        assertThat(device.path("online").asBoolean()).isTrue();
        assertThat(device.path("accessMode").asText()).isEqualTo("simulated");
        assertThat(device.path("capabilities").path("prescription_"+type).asBoolean()).isTrue();
        return device.path("id").longValue();
    }

    private JsonNode create() throws Exception {
        var result=http.perform(auth(post("/api/prescriptions"),"OPERATOR").contentType(MediaType.APPLICATION_JSON).content(createPayload()))
                .andDo(call->{
                    if (call.getResolvedException()!=null) throw new AssertionError("Draft generation failed",call.getResolvedException());
                }).andExpect(status().isCreated()).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray()).path("data");
    }

    private String createPayload() {
        return json.createObjectNode().put("fieldId",field).put("mapType","spray").put("targetPestCode","leaf_spot").toString();
    }

    private MockHttpServletRequestBuilder confirm(long id,String role,String mode,Long device,boolean ack,String reason) {
        return auth(post("/api/prescriptions/{id}/confirm",id),role).contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("executionMode",mode).put("deviceId",device)
                        .put("acknowledgeWarnings",ack).put("overrideBlockReason",reason).toString());
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request,String role) {
        return request.requestAttr(AuthHttp.class.getName()+".user",new AuthService.User(1,role,role,List.of(field)));
    }

    private JsonNode generated() throws Exception {
        return json.readTree("""
                {"sourceMode":"pest_hotspot","zones":{"type":"FeatureCollection","features":[
                {"type":"Feature","geometry":{"type":"Polygon","coordinates":[[[116,34],[116.001,34],[116.001,34.001],[116,34]]]},
                 "properties":{"zone_id":1,"area_mu":10,"dose_per_mu":10,"water_l_per_mu":2,"dose_unit":"g/亩","rate_level":"medium"}}]},
                 "summary":{"total_area_mu":10,"total_dose":100,"dose_unit":"g/亩","saving_pct":25,"estimated_saving_yuan":50},
                 "guardrails":[{"level":"warn","code":"pesticide_label","message":"核对标签"}],
                 "recommendedChemical":{"name":"80%代森锰锌可湿性粉剂","application_method":"叶面喷雾"},
                 "rotationAlternatives":[{"name":"戊唑醇"}]}
                """);
    }
}
