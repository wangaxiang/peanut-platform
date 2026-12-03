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
        http.perform(delete("/api/fields/{id}", own).header("Authorization", operator)).andExpect(status().isForbidden());
        http.perform(get("/api/knowledge/chunks").header("Authorization", viewer)).andExpect(status().isForbidden());
        http.perform(get("/api/knowledge/chunks").header("Authorization", token("ADMIN", own))).andExpect(status().isOk());
        http.perform(get("/api/knowledge/chunks").header("X-Knowledge-Admin-Token", "legacy-integration-key"))
                .andExpect(status().isOk());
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
        http.perform(post("/api/patrol/devices/batch-lifecycle").header("Authorization",admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"enable\",\"deviceIds\":["+device+"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.updated").value(1));
        assertThat(jdbc.queryForObject("SELECT status FROM patrol_device WHERE id=?",String.class,device)).isEqualTo("active");
        http.perform(delete("/api/patrol/devices/{id}/purge",device).header("Authorization",admin))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM patrol_device WHERE id=?",Long.class,device)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM iot_alert_operation WHERE alert_id=?",Long.class,alert)).isZero();
        assertThat(jdbc.queryForObject("SELECT drone_device_id FROM patrol_task WHERE id=?",Long.class,mission)).isNull();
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
