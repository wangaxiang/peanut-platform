package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@EnabledIfEnvironmentVariable(named = "PEANUT_TEST_POSTGIS", matches = "true")
@SpringBootTest(properties = "jwt.secret=pest-integration-test-key-long-enough-for-hs256")
@AutoConfigureMockMvc
class PestWorkbenchPostgisTest {
    private static final String A = """
            {"name":"叶斑病","type":"disease","confidence":0.91,"bbox":[4,4,55,55],"areaRatio":0.26}
            """;
    private static final String B = """
            {"name":"蚜虫","type":"insect","confidence":0.90,"bbox":[60,60,80,80],"areaRatio":0.04}
            """;
    private static final CountDownLatch SCANNED = new CountDownLatch(1);
    private static volatile boolean withExif;
    private static volatile String boxes = A;
    private static HttpServer ai;
    private static Path imageRoot;
    @Autowired MockMvc http;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry props) throws IOException {
        imageRoot = Files.createTempDirectory("peanut-pest-tests-");
        ai = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ai.createContext("/pest/detect", request -> {
            request.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
            String gps = withExif ? "{\"lat\":36.5,\"lng\":117.25}" : "null";
            respond(request, 200, """
                    {"width":100,"height":100,"simulated":false,"imageFormat":"jpg","exifGps":%s,"detections":[%s]}
                    """.formatted(gps, boxes));
        });
        ai.createContext("/pest/model-status", request -> respond(request, 200, """
                {"ready":false,"labels":[{"name":"叶斑病","type":"disease"},{"name":"蚜虫","type":"insect"}],"demoSamples":[]}
                """));
        ai.createContext("/pest/detect-geotiff", request -> {
            respond(request, 503, "{\"detail\":{\"code\":\"MODEL_NOT_CONFIGURED\"}}");
            SCANNED.countDown();
        });
        ai.createContext("/ndvi/process", request -> respond(request, 200,
                "{\"stats\":{\"mean\":0.65},\"ndviPath\":\"ndvi/test.tif\"}"));
        ai.createContext("/v1/forecast", request -> {
            var now = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).withSecond(0).withNano(0);
            respond(request, 200, """
                    {"current":{"time":"%s","temperature_2m":27,"relative_humidity_2m":88,
                        "weather_code":61,"wind_speed_10m":5,"precipitation":0},
                        "daily":{"time":["%s"],"precipitation_probability_max":[80],"precipitation_sum":[2],
                        "wind_speed_10m_max":[8],"weather_code":[61]}}
                    """.formatted(now, now.toLocalDate()));
        });
        ai.start();
        props.add("ai-service.base-url", () -> "http://127.0.0.1:" + ai.getAddress().getPort());
        props.add("weather.open-meteo-url", () -> "http://127.0.0.1:" + ai.getAddress().getPort());
        props.add("patrol.image-directory", () -> imageRoot.toString());
    }

    @AfterAll
    static void cleanupImagesAndServer() throws IOException {
        if (ai != null) ai.stop(0);
        if (imageRoot == null) return;
        try (var files = Files.walk(imageRoot)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
        }
    }

    @Test
    void uploadsDeduplicatesByNameReviewsTreatsAndEnforcesScope() throws Exception {
        long field = field(), other = field();
        String adminName = UUID.randomUUID().toString(), operatorName = UUID.randomUUID().toString();
        try {
            String admin = token(adminName, "ADMIN", field), operator = token(operatorName, "OPERATOR", other);
            withExif = false;
            boxes = A;
            JsonNode first = upload(field, admin, null);
            long one = first.required("id").asLong();
            for (String key : new String[]{"locationLat", "locationLng", "locationSource"}) {
                assertThat(first.path(key).isNull()).isTrue();
            }
            assertThat(alertNames(one)).containsExactly("叶斑病");

            boxes = A + "," + A + "," + B;
            JsonNode second = upload(field, admin, "35");
            long two = second.required("id").asLong();
            assertThat(second.path("locationSource").asText()).isEqualTo("manual_pick");
            assertThat(second.path("locationLat").asDouble()).isEqualTo(35);
            assertThat(second.path("alertSent").asBoolean()).isTrue();
            assertThat(alertNames(two)).containsExactly("蚜虫");

            withExif = true;
            JsonNode third = upload(field, admin, "34");
            long three = third.required("id").asLong();
            assertThat(third.path("locationSource").asText()).isEqualTo("exif_gps");
            assertThat(third.path("locationLat").asDouble()).isEqualTo(36.5);
            assertThat(third.path("locationLng").asDouble()).isEqualTo(117.25);
            assertThat(third.path("alertSent").asBoolean()).isFalse();

            http.perform(get(first.required("imageUrl").asText()).header("Authorization", admin)).andExpect(status().isOk());
            http.perform(get(first.required("imageUrl").asText()).header("Authorization", operator)).andExpect(status().isNotFound());
            http.perform(get("/api/pest/detections/{id}", two).header("Authorization", operator)).andExpect(status().isForbidden());
            http.perform(get("/api/pest/detections").header("Authorization", operator))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
            http.perform(get("/api/pest/detections").header("Authorization", admin).param("fieldId", Long.toString(field))
                    .param("pestName", "蚜虫").param("pestType", "insect").param("source", "manual_upload")
                    .param("includeSimulated", "false").param("handlingStatus", "pending").param("expertStatus", "unreviewed"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(2));
            http.perform(get("/api/pest/detections/map").header("Authorization", admin).param("fieldId", Long.toString(field)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(6));
            http.perform(get("/api/iot/notifications").header("Authorization", admin).param("fieldId", Long.toString(field)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.pestAlerts.length()").value(3));
            http.perform(get("/api/pest/overview").header("Authorization", admin))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.stats.detected_last_7_days").isNumber());
            http.perform(get("/api/pest/overview").header("Authorization", admin).param("fieldId", Long.toString(field)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.risk.rainForecast").value(true))
                    .andExpect(jsonPath("$.data.sprayWindow.status").value("avoid"));

            http.perform(post("/api/pest/detections/{id}/expert", one).header("Authorization", admin)
                    .contentType(MediaType.APPLICATION_JSON).content("""
                            {"status":"revised","pestName":"蚜虫","severity":"medium","advice":"复查叶背"}
                            """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.expertPestName").value("蚜虫"))
                    .andExpect(jsonPath("$.data.severity").value("medium"));
            http.perform(post("/api/pest/detections/{id}/expert", three).header("Authorization", admin)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"rejected\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.handlingStatus").value("ignored"));
            for (int retry = 0; retry < 2; retry++) {
                http.perform(post("/api/pest/detections/{id}/treat", two).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"treated\",\"createFarmEvent\":true}"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.data.treatedEventId").isNumber());
            }
            assertThat(jdbc.queryForList("""
                    SELECT e.event_type FROM farm_event e JOIN pest_detection p ON e.id=p.treated_event_id WHERE p.id=?
                    """, String.class, two)).containsExactly("spray");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM farm_event WHERE field_id=?", Long.class, field)).isEqualTo(1);
        } finally {
            jdbc.update("DELETE FROM pest_detection WHERE field_id IN (?,?)", field, other);
            jdbc.update("""
                    DELETE FROM auth_refresh_session WHERE user_id IN (SELECT id FROM sys_user WHERE username IN (?,?))
                    """, adminName, operatorName);
            jdbc.update("DELETE FROM sys_user WHERE username IN (?,?)", adminName, operatorName);
            jdbc.update("DELETE FROM field WHERE id IN (?,?)", field, other);
        }
    }

    @Test
    void exportsExpertLabelsAndIncludesMapPointsForBoxlessReviews() throws Exception {
        long field = field();
        String adminName = UUID.randomUUID().toString(), operatorName = UUID.randomUUID().toString();
        try {
            String admin = token(adminName, "ADMIN", field), operator = token(operatorName, "OPERATOR", field);
            http.perform(get("/api/pest/dataset/export").header("Authorization", operator)).andExpect(status().isForbidden());
            http.perform(get("/api/pest/dataset/export")).andExpect(status().isUnauthorized());
            jdbc.update("UPDATE field SET sow_date=current_date-7 WHERE id=?", field);
            withExif = false;
            boxes = A.replace("叶斑病", "锈病");
            var agreed = upload(field, admin, "36");
            long agreedId = agreed.required("id").asLong();
            http.perform(get("/api/pest/detections/{id}", agreedId).header("Authorization", admin))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.agronomicCheck.status").value("caution"))
                    .andExpect(jsonPath("$.data.agronomicCheck.stage").value("苗期"))
                    .andExpect(jsonPath("$.data.agronomicCheck.summary").value(org.hamcrest.Matchers.containsString("偏早")));
            review(agreedId, admin, "agreed", null);

            boxes = A + "," + B;
            long revised = upload(field, admin, "36").required("id").asLong();
            review(revised, admin, "revised", "蚜虫");
            boxes = "";
            long boxless = upload(field, admin, "36").required("id").asLong();
            review(boxless, admin, "revised", "蚜虫");
            http.perform(get("/api/pest/detections").header("Authorization", admin).param("fieldId", Long.toString(field))
                    .param("pestName", "蚜虫").param("pestType", "insect"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(2));
            http.perform(get("/api/pest/detections/map").header("Authorization", admin).param("fieldId", Long.toString(field)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(3))
                    .andExpect(jsonPath("$.data[0].id").value(boxless)).andExpect(jsonPath("$.data[0].confidence").value(org.hamcrest.Matchers.nullValue()));

            boxes = A;
            long rejected = upload(field, admin, null).required("id").asLong();
            review(rejected, admin, "rejected", null);
            long simulated = upload(field, admin, null).required("id").asLong();
            review(simulated, admin, "agreed", null);
            jdbc.update("UPDATE pest_detection SET is_simulated=true WHERE id=?", simulated);
            long missingImage = upload(field, admin, null).required("id").asLong();
            review(missingImage, admin, "agreed", null);
            jdbc.update("UPDATE pest_detection SET image_url='/api/pest/images/00000000000000000000000000000000.jpg' WHERE id=?", missingImage);
            http.perform(get("/api/pest/overview").header("Authorization", admin).param("fieldId", Long.toString(field)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.stats.reviewed_real_count").value(5))
                    .andExpect(jsonPath("$.data.stats.reviewed_total_count").value(6));

            var zip = exported(admin, false);
            assertThat(zip.get("classes.txt")).isEqualTo("叶斑病\n锈病\n茎腐病\n白绢病\n蚜虫\n红蜘蛛\n蛴螬\n棉铃虫\n");
            assertThat(zip.get("data.yaml")).contains("1: 锈病", "train: detection.txt");
            assertThat(zip.get("labels/" + agreedId + ".txt")).isEqualTo("1 0.295000 0.295000 0.510000 0.510000\n");
            assertThat(zip.get("labels/" + revised + ".txt").lines()).allMatch(line -> line.startsWith("4 "));
            assertThat(zip.get("labels/" + rejected + ".txt")).isEmpty();
            assertThat(zip).containsKey("images/" + boxless + ".jpg").doesNotContainKeys("labels/" + boxless + ".txt",
                    "images/" + simulated + ".jpg", "images/" + missingImage + ".jpg");
            assertThat(json.readTree(zip.get("manifest.json")).path("classificationOnly").get(0).path("recordId").asLong())
                    .isEqualTo(boxless);
            assertThat(exported(admin, true)).containsKey("images/" + simulated + ".jpg");

            String imageUrl = agreed.required("imageUrl").asText();
            assertThat(alertNames(agreedId)).containsExactly("锈病");
            http.perform(delete("/api/pest/detections/{id}", agreedId).header("Authorization", operator)).andExpect(status().isForbidden());
            http.perform(delete("/api/pest/detections/{id}", agreedId).header("Authorization", admin)).andExpect(status().isOk());
            assertThat(alertNames(agreedId)).isEmpty();
            assertThat(imageRoot.resolve("pest/uploads").resolve(imageUrl.substring(imageUrl.lastIndexOf('/') + 1))).doesNotExist();
        } finally {
            boxes = A;
            withExif = false;
            jdbc.update("DELETE FROM pest_detection WHERE field_id=?", field);
            jdbc.update("""
                    DELETE FROM auth_refresh_session WHERE user_id IN (SELECT id FROM sys_user WHERE username IN (?,?))
                    """, adminName, operatorName);
            jdbc.update("DELETE FROM sys_user WHERE username IN (?,?)", adminName, operatorName);
            jdbc.update("DELETE FROM field WHERE id=?", field);
        }
    }

    private void review(long id, String admin, String status, String name) throws Exception {
        var body = json.createObjectNode().put("status", status);
        if (name != null) body.put("pestName", name);
        http.perform(post("/api/pest/detections/{id}/expert", id).header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(body.toString())).andExpect(status().isOk());
    }

    private Map<String, String> exported(String admin, boolean includeSimulated) throws Exception {
        var request = http.perform(get("/api/pest/dataset/export").header("Authorization", admin)
                .param("includeSimulated", Boolean.toString(includeSimulated))).andExpect(request().asyncStarted()).andReturn();
        byte[] bytes = http.perform(asyncDispatch(request)).andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"peanut-pest-active-learning.zip\""))
                .andReturn().getResponse().getContentAsByteArray();
        var entries = new LinkedHashMap<String, String>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    @Test
    void keepsNdviDoneWhenAutomaticPestScanGets503() throws Exception {
        long field = field();
        try {
            long task = jdbc.queryForObject("INSERT INTO patrol_task(field_id,status) VALUES (?,'paused') RETURNING id", Long.class, field);
            long flight = jdbc.queryForObject("""
                    INSERT INTO patrol_flight(task_id,field_id,status,raw_image_path)
                    VALUES (?,?,'processing','uploads/test.tif') RETURNING id
                    """, Long.class, task, field);
            assertThat(SCANNED.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject("SELECT status FROM patrol_flight WHERE id=?", String.class, flight)).isEqualTo("done");
            assertThat(jdbc.queryForObject("SELECT ndvi_stats->>'mean' FROM patrol_flight WHERE id=?", String.class, flight)).isEqualTo("0.65");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pest_detection WHERE flight_id=?", Long.class, flight)).isZero();
        } finally {
            jdbc.update("DELETE FROM pest_detection WHERE field_id=?", field);
            jdbc.update("DELETE FROM field WHERE id=?", field);
        }
    }

    private JsonNode upload(long field, String token, String lat) throws Exception {
        var image = new MockMultipartFile("file", "peanut.jpg", "image/jpeg", new byte[]{1, 2, 3});
        var request = multipart("/api/pest/detect/upload").file(image).param("fieldId", Long.toString(field))
                .header("Authorization", token);
        if (lat != null) request.param("lat", lat).param("lng", "118");
        return json.readTree(http.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .required("data");
    }

    private java.util.List<String> alertNames(long detection) {
        return jdbc.queryForList("SELECT pest_name FROM pest_alert_log WHERE detection_id=?", String.class, detection);
    }

    private long field() {
        return jdbc.queryForObject("""
                INSERT INTO field(name,geometry,area_mu)
                VALUES ('pest-test',ST_GeomFromText('POLYGON((117 36,118 36,118 37,117 37,117 36))',4326),10) RETURNING id
                """, Long.class);
    }

    private String token(String user, String role, long field) throws Exception {
        jdbc.update("INSERT INTO sys_user(username,password_hash,role,field_ids) VALUES (?,?,?,ARRAY[?]::bigint[])",
                user, new BCryptPasswordEncoder().encode("password-123"), role, field);
        var response = http.perform(post("/api/auth/login").header("X-Peanut-Auth", "1").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", user, "password", "password-123"))))
                .andExpect(status().isOk()).andReturn().getResponse();
        return "Bearer " + json.readTree(response.getContentAsByteArray()).required("data").required("accessToken").asText();
    }

    private static void respond(HttpExchange request, int status, String body) throws IOException {
        try (request) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            request.getResponseHeaders().set("Content-Type", "application/json");
            request.sendResponseHeaders(status, bytes.length);
            request.getResponseBody().write(bytes);
        }
    }
}
