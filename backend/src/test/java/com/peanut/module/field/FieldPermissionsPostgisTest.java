package com.peanut.module.field;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@EnabledIfEnvironmentVariable(named = "PEANUT_TEST_POSTGIS", matches = "true")
@SpringBootTest(properties = {"jwt.secret=integration-test-key-long-enough-for-hs256",
        "knowledge.admin-token=legacy-integration-key"})
@AutoConfigureMockMvc
@Transactional
class FieldPermissionsPostgisTest {
    @Autowired MockMvc http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired com.peanut.module.patrol.PatrolDeviceService patrolDevices;

    @Test
    void enforcesFieldScopeAndAllowsOperatorsToManageEvents() throws Exception {
        long own = field("授权地块");
        long other = field("未授权地块");
        String viewer = token("VIEWER", own);
        String operator = token("OPERATOR", own);
        String event = "{\"eventType\":\"sow\",\"eventDate\":\"2026-05-03\"}";
        http.perform(get("/api/fields/{id}", own)).andExpect(status().isUnauthorized());
        http.perform(get("/api/fields/{id}", other).header("Authorization", operator)).andExpect(status().isForbidden());
        http.perform(get("/api/fields/{id}/weather", other).header("Authorization", viewer)).andExpect(status().isForbidden());
        http.perform(get("/api/fields/{id}/events", own).header("Authorization", viewer)).andExpect(status().isOk());
        http.perform(post("/api/fields/{id}/events", own).header("Authorization", viewer)
                .contentType(MediaType.APPLICATION_JSON).content(event)).andExpect(status().isForbidden());
        var created = http.perform(post("/api/fields/{id}/events", own).header("Authorization", operator)
                .contentType(MediaType.APPLICATION_JSON).content(event)).andExpect(status().isOk()).andReturn();
        long eventId = json.readTree(created.getResponse().getContentAsString()).path("data").path("id").asLong();
        http.perform(delete("/api/fields/{id}/events/{eventId}", other, eventId).header("Authorization", operator))
                .andExpect(status().isForbidden());
        http.perform(delete("/api/fields/{id}/events/{eventId}", own, eventId).header("Authorization", viewer))
                .andExpect(status().isForbidden());
        http.perform(delete("/api/fields/{id}/events/{eventId}", own, eventId).header("Authorization", operator))
                .andExpect(status().isOk());
        http.perform(post("/api/fields/{id}/events", own).header("Authorization", operator)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventType\":\"inspect\",\"eventDate\":\"2026-05-03\",\"remark\":\"告警巡检\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.eventType").value("inspect"));
        http.perform(get("/api/fields/{id}/events", own).header("Authorization", viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].eventType").value("inspect"));
        http.perform(delete("/api/fields/{id}", own).header("Authorization", operator)).andExpect(status().isForbidden());
        http.perform(get("/api/knowledge/chunks").header("Authorization", viewer)).andExpect(status().isForbidden());
        http.perform(get("/api/knowledge/chunks").header("Authorization", token("ADMIN", own))).andExpect(status().isOk());
        http.perform(get("/api/knowledge/chunks").header("X-Knowledge-Admin-Token", "legacy-integration-key"))
                .andExpect(status().isOk());
    }

    @Test
    void scopesSeasonAndEconomicsAndDeduplicatesLinkedActuals() throws Exception {
        long own=field("季内授权田");
        long other=field("季内隔离田");
        jdbc.update("UPDATE field SET area_mu=10,sow_date=(now() AT TIME ZONE 'Asia/Shanghai')::date-48 WHERE id=?",own);
        long waterEvent=jdbc.queryForObject("""
                INSERT INTO farm_event(field_id,event_type,event_date,operator,remark)
                VALUES (?,'irrigate',(now() AT TIME ZONE 'Asia/Shanghai')::date,'local-admin','1.234567/2.345678')
                RETURNING id
                """,Long.class,own);
        long sprayEvent=jdbc.queryForObject("""
                INSERT INTO farm_event(field_id,event_type,event_date) VALUES (?,'spray',(now() AT TIME ZONE 'Asia/Shanghai')::date)
                RETURNING id
                """,Long.class,own);
        jdbc.update("""
                INSERT INTO farm_event(field_id,event_type,event_date) VALUES (?,'spray',(now() AT TIME ZONE 'Asia/Shanghai')::date)
                """,own);
        long fert=jdbc.queryForObject("""
                INSERT INTO prescription_map(field_id,map_type,zones,status,executed_at,summary)
                VALUES (?,'fertilize','{}','executed',now(),'{"total_n_kg":10,"estimated_saving_yuan":30}') RETURNING id
                """,Long.class,own);
        jdbc.update("""
                INSERT INTO prescription_map(field_id,map_type,zones,status,executed_at,farm_event_id,summary)
                VALUES (?,'spray','{}','executed',now(),?,'{"total_area_mu":3}')
                """,own,sprayEvent);
        long device=jdbc.queryForObject("""
                INSERT INTO irrigation_device(field_id,device_sn) VALUES (?,'economics-fixture') RETURNING id
                """,Long.class,own);
        jdbc.update("""
                INSERT INTO irrigation_task(field_id,device_id,zone_ids,trigger_type,status,mode,actual_water_m3,
                      actual_fertilizer,finished_at,prescription_id,farm_event_id,is_simulated)
                VALUES (?, ?, ARRAY[1],'manual','done','fertigation',57.60,'{"nKg":50}',now(),?,?,true)
                """,own,device,fert,waterEvent);
        jdbc.update("""
                INSERT INTO irrigation_task(field_id,device_id,zone_ids,trigger_type,status,mode,actual_water_m3,
                     fertilizer,actual_fertilizer,finished_at)
                VALUES (?, ?, ARRAY[1],'manual','done','fertigation',1.00,'{"nKg":50,"pKg":4}','{"nKg":2}',now())
                """,own,device);
        jdbc.update("""
                INSERT INTO irrigation_event_log(field_id,event_type,summary,payload)
                VALUES (?,'rain_skip','测试避灌','{"savedWaterM3":10}')
                """,own);
        String operator=token("OPERATOR",own);
        String viewer=token("VIEWER",own);
        http.perform(get("/api/fields/{id}/storyboard",own).header("Authorization",viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.stages.length()").value(6))
                .andExpect(jsonPath("$.data.summary.totalWaterM3").value(58.60))
                .andExpect(jsonPath("$.data.summary.totalFarmEvents").value(1))
                .andExpect(jsonPath("$.data.summary.totalPrescriptions").value(2))
                .andExpect(result->assertThat(result.getResponse().getContentAsString()).doesNotContain("local-admin","1.234567"));
        http.perform(get("/api/fields/{id}/storyboard",other).header("Authorization",operator))
                .andExpect(status().isForbidden());
        http.perform(get("/api/fields/economics").header("Authorization",viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.byField.length()").value(1))
                .andExpect(jsonPath("$.data.byField[0].fieldId").value((int)own))
                .andExpect(jsonPath("$.data.totals.waterCostYuan").value(70.32))
                .andExpect(jsonPath("$.data.totals.fertilizerCostYuan").value(120))
                .andExpect(jsonPath("$.data.totals.pesticideCostYuan").value(416))
                .andExpect(jsonPath("$.data.totals.precisionSavingYuan").value(42))
                .andExpect(jsonPath("$.data.hasSimulatedData").value(true));
        http.perform(get("/api/fields/economics").param("fieldId",Long.toString(other)).header("Authorization",viewer))
                .andExpect(status().isForbidden());
        String profile="""
                {"waterYuanPerM3":2,"fertilizerYuanPerKgPure":7.5,"pesticideYuanPerMu":32,
                 "baseFarmingYuanPerMu":0,"targetYieldKgPerMu":350,"peanutPriceYuanPerKg":8.6}
                """;
        http.perform(put("/api/fields/{id}/economics-profile",own).header("Authorization",viewer)
                .contentType(MediaType.APPLICATION_JSON).content(profile)).andExpect(status().isForbidden());
        http.perform(put("/api/fields/{id}/economics-profile",other).header("Authorization",operator)
                .contentType(MediaType.APPLICATION_JSON).content(profile)).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM field_economics_profile WHERE field_id=?",Long.class,own)).isZero();
        http.perform(put("/api/fields/{id}/economics-profile",own).header("Authorization",operator)
                .contentType(MediaType.APPLICATION_JSON).content(profile)).andExpect(status().isOk());
        http.perform(get("/api/fields/economics").param("fieldId",Long.toString(own)).header("Authorization",viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.profile.waterYuanPerM3").value(2))
                .andExpect(jsonPath("$.data.totals.waterCostYuan").value(117.20))
                .andExpect(jsonPath("$.data.totals.baseFarmingCostYuan").value(0));
    }

    @Test
    void archivesRestoresAndPurgesDevicesWhileProtectingActivePatrols() throws Exception {
        long field = field("设备生命周期隔离地块");
        String admin = token("ADMIN", field);
        String viewer = token("VIEWER", field);
        long device = lifecycleDrone(field);
        long group = jdbc.queryForObject("INSERT INTO iot_device_group(group_name) VALUES (?) RETURNING id",
                Long.class, "lifecycle-"+UUID.randomUUID());
        jdbc.update("INSERT INTO iot_device_group_member(group_id,device_id) VALUES (?,?)",group,device);
        jdbc.update("INSERT INTO iot_device_metric_capability(device_id,metric_code) VALUES (?,'battery_pct')",device);
        long alert = jdbc.queryForObject("""
                INSERT INTO iot_alert(device_id,alert_type,source,severity,dedupe_key,title,message)
                VALUES (?,'offline','real','warning',?,'测试告警','测试') RETURNING id
                """, Long.class, device, "lifecycle-"+UUID.randomUUID());
        jdbc.update("INSERT INTO iot_alert_operation(alert_id,action,actor) VALUES (?,'acknowledge','test')",alert);
        long mission = jdbc.queryForObject("""
                INSERT INTO patrol_task(field_id,drone_device_id,status,task_name)
                VALUES (?,?,'active','生命周期测试任务') RETURNING id
                """, Long.class, field, device);
        http.perform(delete("/api/patrol/devices/{id}/purge",device).header("Authorization",viewer))
                .andExpect(status().isForbidden());
        http.perform(delete("/api/patrol/devices/{id}/purge",device).header("Authorization",admin))
                .andExpect(status().isConflict());
        jdbc.update("UPDATE patrol_task SET status='paused' WHERE id=?",mission);
        http.perform(post("/api/patrol/devices/{id}/retire",device).header("Authorization",admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("retired"));
        http.perform(get("/api/patrol/devices").param("status","in_use").param("fieldId",Long.toString(field))
                .header("Authorization",admin)).andExpect(jsonPath("$.data.totalElements").value(0));
        http.perform(post("/api/patrol/devices/{id}/reactivate",device).header("Authorization",admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enable\":false}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("inactive"));
        http.perform(post("/api/patrol/devices/batch").header("Authorization",admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"enable\",\"deviceIds\":["+device+"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(1));
        assertThat(jdbc.queryForObject("SELECT status FROM patrol_device WHERE id=?",String.class,device)).isEqualTo("active");
        http.perform(delete("/api/patrol/devices/{id}/purge",device).header("Authorization",admin))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM patrol_device WHERE id=?",Long.class,device)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM iot_alert_operation WHERE alert_id=?",Long.class,alert)).isZero();
        assertThat(jdbc.queryForObject("SELECT drone_device_id FROM patrol_task WHERE id=?",Long.class,mission)).isNull();
    }

    @Test
    void retiresAndUnbindsOnlyAfterRunningFlightsFinish() throws Exception {
        long field = field("退役验证地块");
        String admin = token("ADMIN", field);
        long device = lifecycleDrone(field);
        long task = mission(field, device);
        long flight = flight(field, device, task, "pending");
        jdbc.update("""
                INSERT INTO iot_device_credential(device_id,credential_name,secret_hash)
                VALUES (?,'test','unused-integration-hash')
                """,device);

        http.perform(post("/api/patrol/devices/{id}/retire",device).param("unbindTasks","true")
                .header("Authorization",admin)).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT enabled FROM iot_device_credential WHERE device_id=?",
                Boolean.class,device)).isTrue();
        jdbc.update("UPDATE patrol_flight SET status='done' WHERE id=?",flight);
        http.perform(post("/api/patrol/devices/{id}/retire",device).param("unbindTasks","true")
                .header("Authorization",admin)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT enabled FROM iot_device_credential WHERE device_id=?",
                Boolean.class,device)).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM patrol_task WHERE id=?",String.class,task)).isEqualTo("paused");
        assertThat(jdbc.queryForObject("SELECT drone_device_id FROM patrol_task WHERE id=?",Long.class,task)).isNull();
        http.perform(delete("/api/patrol/devices/{id}/permanent",device).header("Authorization",admin))
                .andExpect(status().isConflict());
        long maintained = lifecycleDrone(field);
        jdbc.update("""
                INSERT INTO patrol_device_maintenance(device_id,maintenance_type,status,description)
                VALUES (?,'inspection','completed','验证')
                """,maintained);
        http.perform(delete("/api/patrol/devices/{id}/permanent",maintained).header("Authorization",admin))
                .andExpect(status().isConflict());
    }

    @Test
    void clearsOnlySimulatedDevicesAndTheirPendingFlightsFromSelectedField() throws Exception {
        long field = field("模拟套件验证地块");
        String admin = token("ADMIN", field);
        long real = lifecycleDrone(field);
        http.perform(post("/api/patrol/devices/batch").header("Authorization",admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"purge_simulated\",\"deviceIds\":["+real+"]}")).andExpect(status().isConflict());
        long simulated = lifecycleDrone(field);
        jdbc.update("UPDATE patrol_device SET access_mode='simulated',protocol='simulator' WHERE id=?",simulated);
        String sn = jdbc.queryForObject("SELECT device_sn FROM patrol_device WHERE id=?",String.class,simulated);
        long task = mission(field, simulated);
        long flight = flight(field, simulated, task, "pending");
        http.perform(delete("/api/iot/simulator/kits/{fieldId}",field).header("Authorization",admin))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM patrol_device WHERE device_sn=?",Long.class,sn)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM patrol_device WHERE id=?",Long.class,real)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM patrol_task WHERE id=?",Long.class,task)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM patrol_flight WHERE id=?",Long.class,flight)).isZero();
    }

    @Test
    void editsAndSoftDeletesTasksWithoutDeletingFlightHistory() throws Exception {
        long field = field("巡田任务验证地块");
        String admin = token("ADMIN",field);
        long drone = lifecycleDrone(field);
        long replacement = lifecycleDrone(field);
        long task = mission(field,drone);
        long flight = flight(field,drone,task,"pending");
        var payload = json.createObjectNode().put("taskName","更新后的航线").put("droneDeviceId",replacement)
                .put("scheduleCron","0 8 * * *").set("routeGeojson",json.readTree("""
                        {"type":"FeatureCollection","features":[
                          {"type":"Feature","geometry":{"type":"Point","coordinates":[116,39]}},
                          {"type":"Feature","geometry":{"type":"Point","coordinates":[116.001,39.001]}}
                        ]}
                        """));

        http.perform(put("/api/patrol/tasks/{id}",task).header("Authorization",admin)
                .contentType(MediaType.APPLICATION_JSON).content(payload.toString())).andExpect(status().isConflict());
        http.perform(delete("/api/patrol/tasks/{id}",task).header("Authorization",admin))
                .andExpect(status().isConflict());
        jdbc.update("UPDATE patrol_flight SET status='done' WHERE id=?",flight);
        http.perform(put("/api/patrol/tasks/{id}",task).header("Authorization",admin)
                .contentType(MediaType.APPLICATION_JSON).content(payload.toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.taskName").value("更新后的航线"))
                .andExpect(jsonPath("$.data.droneDeviceId").value(replacement));
        http.perform(delete("/api/patrol/tasks/{id}",task).header("Authorization",admin)).andExpect(status().isOk());
        http.perform(get("/api/patrol/tasks").param("fieldId",Long.toString(field)).header("Authorization",admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
        assertThat(jdbc.queryForObject("SELECT status FROM patrol_task WHERE id=?",String.class,task)).isEqualTo("deleted");
        assertThat(jdbc.queryForObject("SELECT drone_device_id FROM patrol_flight WHERE id=?",Long.class,flight))
                .isEqualTo(drone);
    }

    @Test
    void keepsProductionMonitoringSeparateAndCountsBeyondNotificationPreview() throws Exception {
        long field=field("生产与模拟隔离");
        String viewer=token("VIEWER",field);
        long real=lifecycleDrone(field);
        long simulated=lifecycleDrone(field);
        jdbc.update("UPDATE patrol_device SET access_mode='simulated',protocol='simulator' WHERE id=?",simulated);
        jdbc.update("""
                UPDATE patrol_device SET online=true,maintenance_interval_days=60,next_maintenance_at=now(),
                  latest_metrics=jsonb_build_object('soil_temp_c',jsonb_build_object('value',?, 'quality','good',
                      'timestamp',(now()-make_interval(secs=>?))::text)) WHERE id=?
                """,25,90,real);
        jdbc.update("""
                UPDATE patrol_device SET online=true,maintenance_interval_days=60,next_maintenance_at=now(),
                  latest_metrics=jsonb_build_object('soil_temp_c',jsonb_build_object('value',35,'quality','good',
                      'timestamp',now()::text)) WHERE id=?
                """,simulated);
        for(int i=0;i<7;i++) {
            long device=i==6?simulated:real;
            jdbc.update("""
                    INSERT INTO iot_alert(device_id,field_id,alert_type,source,severity,dedupe_key,title,message)
                    VALUES (?,?,'offline',?,'warning',?,'测试告警','测试')
                    """,device,field,i==6?"simulated":"real","production-"+i);
        }
        jdbc.update("""
                INSERT INTO iot_device_metric_capability(device_id,metric_code) VALUES (?,'soil_temp_c'),(?,'soil_temp_c')
                """,real,simulated);
        http.perform(get("/api/iot/overview").header("Authorization",viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
        http.perform(get("/api/iot/overview").param("source","all").header("Authorization",viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.metrics[0].deviceId").value(real))
                .andExpect(jsonPath("$.data.metrics[0].reading.value").value(25));
        http.perform(get("/api/iot/alerts").header("Authorization",viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(6));
        http.perform(get("/api/iot/notifications").header("Authorization",viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.alerts.length()").value(5))
                .andExpect(jsonPath("$.data.alertTotal").value(6))
                .andExpect(jsonPath("$.data.maintenanceTotal").value(1));
        http.perform(get("/api/iot/notifications").param("includeSimulated","true").header("Authorization",viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.alertTotal").value(7))
                .andExpect(jsonPath("$.data.realAlertTotal").value(6))
                .andExpect(jsonPath("$.data.maintenanceTotal").value(2))
                .andExpect(jsonPath("$.data.realMaintenanceTotal").value(1));
    }

    @Test
    void savesAnOfflineDronePlanButRequiresOnlineAndWriteAccessForFlight() throws Exception {
        long field=field("离线巡田规划");
        long drone=lifecycleDrone(field);
        String operator=token("OPERATOR",field);
        String viewer=token("VIEWER",field);
        jdbc.update("UPDATE patrol_device SET status='active',online=false WHERE id=?",drone);
        var payload=json.createObjectNode().put("taskName","离线航线").put("fieldId",field)
                .put("droneDeviceId",drone).put("scheduleCron","0 8 * * 1")
                .set("routeGeojson",json.readTree("""
                        {"type":"FeatureCollection","features":[
                          {"type":"Feature","geometry":{"type":"Point","coordinates":[116,39]}},
                          {"type":"Feature","geometry":{"type":"Point","coordinates":[116.001,39.001]}}
                        ]}
                        """));
        http.perform(post("/api/patrol/tasks").header("Authorization",viewer)
                .contentType(MediaType.APPLICATION_JSON).content(payload.toString())).andExpect(status().isForbidden());
        var created=http.perform(post("/api/patrol/tasks").header("Authorization",operator)
                .contentType(MediaType.APPLICATION_JSON).content(payload.toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.droneAccessMode").value("real"))
                .andExpect(jsonPath("$.data.droneOnline").value(false)).andReturn();
        long id=json.readTree(created.getResponse().getContentAsString()).path("data").path("id").asLong();
        http.perform(post("/api/patrol/tasks/{id}/flights",id).header("Authorization",viewer)).andExpect(status().isForbidden());
        http.perform(post("/api/patrol/tasks/{id}/flights",id).header("Authorization",operator)).andExpect(status().isConflict());
    }

    @Test
    void mapSnapshotReturnsOnlyAuthorizedFieldsAndTheLatestGoodReadings() throws Exception {
        long field=field("地图指标验证");
        long other=field("地图越权验证");
        String viewer=token("VIEWER",field);
        long device=lifecycleDrone(field);
        jdbc.update("UPDATE field SET field_capacity_vwc=30 WHERE id=?",field);
        jdbc.update("""
                UPDATE patrol_device SET online=true,latest_metrics='{
                  "soil_moisture_vwc_pct":{"value":18,"quality":"good","timestamp":"2026-05-01T05:03:00Z"},
                  "soil_temp_c":{"value":24,"quality":"good","timestamp":"2026-05-01T05:02:00Z"}
                }' WHERE id=?
                """,device);
        long task=mission(field,device);
        long flight=flight(field,device,task,"done");
        jdbc.update("UPDATE patrol_flight SET ndvi_stats='{ \"mean\":0.63 }' WHERE id=?",flight);
        jdbc.update("""
                INSERT INTO iot_alert(device_id,field_id,alert_type,source,severity,dedupe_key,title,message,status)
                VALUES (?,?,'offline','real','warning','map-snapshot-open','告警','测试','active'),
                       (?,?,'offline','real','warning','map-snapshot-resolved','告警','测试','resolved')
                """,device,field,device,field);
        http.perform(get("/api/fields/map-metrics").header("Authorization",viewer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].fieldId").value(field))
                .andExpect(jsonPath("$.data[0].relativeFcPct").value(60))
                .andExpect(jsonPath("$.data[0].soilTempC").value(24))
                .andExpect(jsonPath("$.data[0].ndviStats.mean").value(0.63))
                .andExpect(jsonPath("$.data[0].onlineDeviceCount").value(1))
                .andExpect(jsonPath("$.data[0].activeAlertCount").value(1))
                .andExpect(jsonPath("$.data[0].unclosedAlertCount").value(2));
        http.perform(get("/api/fields/{id}/summary",other).header("Authorization",viewer)).andExpect(status().isForbidden());
    }

    @Test
    void registersWeatherStationAndCompletesPeriodicInspection() throws Exception {
        long field=field("定检隔离地块");
        String admin=token("ADMIN",field);
        String viewer=token("VIEWER",field);
        var payload=json.createObjectNode().put("deviceType","weather_station").put("deviceName","定检测试站")
                .put("deviceSn","STEP1-"+UUID.randomUUID()).put("fieldId",field)
                .put("accessMode","simulated").put("protocol","simulator");
        payload.putArray("metricCodes").add("air_temp_c");
        var response=http.perform(post("/api/patrol/devices").header("Authorization",admin)
                .contentType(MediaType.APPLICATION_JSON).content(payload.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.maintenanceIntervalDays").value(60))
                .andExpect(jsonPath("$.data.installedAt").isNotEmpty()).andReturn();
        long id=json.readTree(response.getResponse().getContentAsString()).path("data").path("id").asLong();
        http.perform(post("/api/iot/simulator/devices/{id}/start",id).header("Authorization",admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"scenario\":\"soil_dry\"}"))
                .andExpect(status().isBadRequest());
        http.perform(post("/api/patrol/devices/{id}/maintenance/complete-inspection",id)
                .header("Authorization",viewer)).andExpect(status().isForbidden());
        http.perform(post("/api/patrol/devices/{id}/maintenance/complete-inspection",id)
                .header("Authorization",admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("completed"));
        assertThat(jdbc.queryForObject("""
                SELECT extract(epoch FROM (next_maintenance_at-last_maintenance_at))::bigint
                FROM patrol_device WHERE id=?
                """,Long.class,id)).isEqualTo(60L*86400);
        jdbc.update("UPDATE patrol_device SET next_maintenance_at=now()-interval '1 day' WHERE id=?",id);
        for (int i=0;i<2;i++) org.springframework.test.util.ReflectionTestUtils.invokeMethod(patrolDevices,"reviewMaintenance");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM iot_device_event WHERE device_id=? AND event_type='maintenance_due'",
                Long.class,id)).isOne();
        http.perform(get("/api/iot/devices/map").param("fieldId",Long.toString(field)).header("Authorization",admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.devices[0].maintenanceIntervalDays").value(60));
    }

    private long mission(long field, long drone) {
        return jdbc.queryForObject("""
                INSERT INTO patrol_task(field_id,drone_device_id,status,task_name)
                VALUES (?,?,'active','隔离测试任务') RETURNING id
                """,Long.class,field,drone);
    }

    private long flight(long field, long drone, long task, String status) {
        return jdbc.queryForObject("""
                INSERT INTO patrol_flight(task_id,field_id,drone_device_id,status)
                VALUES (?,?,?,?) RETURNING id
                """,Long.class,task,field,drone,status);
    }

    private long lifecycleDrone(long field) {
        return jdbc.queryForObject("""
                INSERT INTO patrol_device(device_type,device_sn,device_name,field_id)
                VALUES ('drone',?,'测试无人机',?) RETURNING id
                """, Long.class, "LIFECYCLE-"+UUID.randomUUID(),field);
    }

    private long field(String name) {
        return jdbc.queryForObject("""
                INSERT INTO field(name, area_mu, geometry) VALUES (?, 1,
                  ST_GeomFromText('POLYGON((116 39,116.01 39,116 39.01,116 39))',4326)) RETURNING id
                """, Long.class, name);
    }

    private String token(String role, long field) throws Exception {
        String username = "scope-" + UUID.randomUUID();
        String password = "disposable-integration-password";
        jdbc.update("INSERT INTO sys_user(username,password_hash,role,field_ids) VALUES (?,?,?,ARRAY[?]::bigint[])",
                username, new BCryptPasswordEncoder().encode(password), role, field);
        var response = http.perform(post("/api/auth/login").header("X-Peanut-Auth", "1")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("username", username).put("password", password).toString()))
                .andExpect(status().isOk()).andReturn().getResponse();
        return "Bearer " + json.readTree(response.getContentAsString()).path("data").path("accessToken").asText();
    }
}
