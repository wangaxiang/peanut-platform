package com.peanut.module.field;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
