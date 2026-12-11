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
    private static final java.util.concurrent.atomic.AtomicInteger HEATMAP_CALLS = new java.util.concurrent.atomic.AtomicInteger();
    private static volatile String boxes = A;
    private static volatile boolean fusionOffline;
    private static volatile String fusionInput;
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
            var input = new String(request.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            if (input.contains("name=\"demo_sample\"")) {
                respond(request, 200, "{\"width\":100,\"height\":100,\"simulated\":true,\"imageBase64\":\"AQID\",\"detections\":[" + A + "]}");
                return;
            }
            String gps = withExif ? "{\"lat\":36.5,\"lng\":117.25}" : "null";
            respond(request, 200, """
                    {"width":100,"height":100,"simulated":false,"imageFormat":"jpg","exifGps":%s,"detections":[%s],
                    "engine":"onnxruntime","inferenceMs":123.4,"slicingMode":"adaptive","tileCount":3,
                    "suspectedDetections":[{"name":"锈病","confidence":0.35,"areaRatio":0.02}],
                    "uncertainty":{"imagePhash":"0123456789abcdef","marginUncertainty":0.61,"ttaDisagreement":0.1}}
                    """.formatted(gps, boxes));
        });
        ai.createContext("/pest/explain", request -> {
            HEATMAP_CALLS.incrementAndGet();
            request.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
            byte[] png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aPioAAAAASUVORK5CYII=");
            try (request) {
                request.getResponseHeaders().set("Content-Type", "image/png");
                request.sendResponseHeaders(200,png.length);
                request.getResponseBody().write(png);
            }
        });
        ai.createContext("/pest/fusion/rescore", request -> {
            fusionInput = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            respond(request, fusionOffline ? 503 : 200, """
                    {"fusionMode":"bayesian_prior","agronomicConflict":false,"needsReview":false,
                     "summary":"融合已完成","candidates":[]}
                    """);
        });
        ai.createContext("/pest/detect-video", request -> {
            request.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
            respond(request, 200, """
                    {"width":100,"height":100,"simulated":false,"detections":[%s],"imageBase64":"AQID",
                     "engine":"pytorch","durationSec":3.0,"sampledFrames":3,"affectedFrames":2,"infectionRate":0.667,
                     "classSummary":[],"keyFrames":[]}
                    """.formatted(A));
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
                        "weather_code":61,"wind_speed_10m":5,"wind_direction_10m":45,"precipitation":0},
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
    void includesSimulatedDetectionsInTrendAndWarningButExcludesRejectedAndIgnored() throws Exception {
        long field=field();
        String name=UUID.randomUUID().toString();
        try {
            String admin=token(name,"ADMIN",field);
            jdbc.update("""
                    INSERT INTO pest_detection(field_id,source,image_url,detections,is_simulated,handling_status,expert_status)
                    VALUES (?,'manual_upload','fixture',?::jsonb,true,'pending','unreviewed'),
                           (?,'manual_upload','fixture',?::jsonb,true,'pending','unreviewed'),
                           (?,'manual_upload','fixture',?::jsonb,true,'pending','unreviewed'),
                           (?,'manual_upload','fixture',?::jsonb,true,'ignored','unreviewed'),
                           (?,'manual_upload','fixture',?::jsonb,true,'pending','rejected')
                    """,field,"["+A+"]",field,"["+A+"]",field,"["+B+"]",field,"["+B+"]",field,"["+B+"]");
            http.perform(get("/api/pest/overview").header("Authorization",admin).param("fieldId",Long.toString(field)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.stats.detected_last_7_days").value(3))
                    .andExpect(jsonPath("$.data.stats.pending_count").value(3))
                    .andExpect(jsonPath("$.data.monitoringTrend.includesSimulated").value(true))
                    .andExpect(jsonPath("$.data.monitoringTrend.dailySeries[13].totalInstances").value(3))
                    .andExpect(jsonPath("$.data.monitoringTrend.outbreakWarning.recentCount").value(3))
                    .andExpect(jsonPath("$.data.monitoringTrend.dominantPest").value("叶斑病"));
        } finally {
            jdbc.update("DELETE FROM pest_detection WHERE field_id=?",field);
            jdbc.update("DELETE FROM auth_refresh_session WHERE user_id IN (SELECT id FROM sys_user WHERE username=?)",name);
            jdbc.update("DELETE FROM sys_user WHERE username=?",name);
            jdbc.update("DELETE FROM field WHERE id=?",field);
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
                    .andExpect(jsonPath("$.data.agronomicCheck.stage").value("出苗期"))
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

    @Test
    void ranksReviewClustersExportsExpertBoxesAndServesMonitoring() throws Exception {
        long field = field(), other = field();
        String adminName = UUID.randomUUID().toString(), operatorName = UUID.randomUUID().toString();
        Long trap = null;
        try {
            String admin = token(adminName, "ADMIN", field), operator = token(operatorName, "OPERATOR", other);
            boxes = A;
            long primary = upload(field, admin, "36").required("id").asLong();
            long similar = upload(field, admin, "36").required("id").asLong();
            jdbc.update("UPDATE pest_detection SET image_phash='0123456789abcdef',uncertainty_score=1,tta_disagreement=1, fusion_result='{\"agronomicConflict\":true}' WHERE id=?", primary);
            jdbc.update("UPDATE pest_detection SET image_phash='0123456789abcdee',uncertainty_score=.1,tta_disagreement=0 WHERE id=?", similar);
            http.perform(get("/api/pest/review-queue").header("Authorization", admin).param("fieldId", Long.toString(field)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].id").value(primary))
                    .andExpect(jsonPath("$.data[0].similarCount").value(1))
                    .andExpect(jsonPath("$.data[0].similarIds[0]").value(similar));
            http.perform(get("/api/pest/review-queue").header("Authorization", operator).param("fieldId", Long.toString(field)))
                    .andExpect(status().isForbidden());

            int initialHeatmaps = HEATMAP_CALLS.get();
            http.perform(get("/api/pest/detections/{id}/heatmap", primary).header("Authorization", operator))
                    .andExpect(status().isForbidden());
            for (int i=0; i<2; i++) http.perform(get("/api/pest/detections/{id}/heatmap", primary).header("Authorization", admin))
                    .andExpect(status().isOk()).andExpect(content().contentType("image/png"));
            assertThat(HEATMAP_CALLS.get()).isEqualTo(initialHeatmaps+1);

            String edited = """
                    {"status":"revised","expertBoxes":[{"name":"叶斑病","type":"disease","bbox":[10,10,30,30],"source":"expert_added"}]}
                    """;
            http.perform(post("/api/pest/detections/{id}/expert", primary).header("Authorization", admin)
                    .contentType(MediaType.APPLICATION_JSON).content(edited.replace("30,30","130,30"))).andExpect(status().isBadRequest());
            http.perform(post("/api/pest/detections/{id}/expert", primary).header("Authorization", admin)
                    .contentType(MediaType.APPLICATION_JSON).content(edited.replace("expert_added","ai_adjusted")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.detections[0].bbox[0]").value(4));
            boxes = "";
            long added = upload(field, admin, "36").required("id").asLong();
            http.perform(post("/api/pest/detections/{id}/expert", added).header("Authorization", admin)
                    .contentType(MediaType.APPLICATION_JSON).content(edited)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.expertPestName").value("叶斑病"))
                    .andExpect(jsonPath("$.data.expertBoxes[0].areaRatio").value(.04));
            var data = exported(admin, false);
            var manifest = json.readTree(data.get("manifest.json"));
            assertThat(manifest.path("correction_samples").get(0).path("recordId").asLong()).isEqualTo(primary);
            assertThat(manifest.path("added_positives").get(0).path("recordId").asLong()).isEqualTo(added);
            assertThat(data.get("labels/"+added+".txt")).startsWith("0 ");
            for (var line : data.get("env_snapshots.jsonl").lines().toList()) {
                var row = json.readTree(line);
                assertThat(row.has("env_snapshot") && row.has("label") && row.has("vision_features")).isTrue();
                assertThat(line).doesNotContain("expertBoxes","expertStatus","priorityScore");
            }

            jdbc.update("UPDATE pest_detection SET created_at=now()-interval '10 days',treated_at=now()-interval '4 days',handling_status='treated' WHERE id=?", similar);
            jdbc.update("UPDATE pest_detection SET created_at=now()-interval '2 days' WHERE id=?", primary);
            http.perform(get("/api/pest/detections/{id}", similar).header("Authorization", admin))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.efficacy.followUpDetectionId").value(primary))
                    .andExpect(jsonPath("$.data.efficacy.reductionPct").value(84.6));
            boxes = A;
            upload(field, admin, "36");
            upload(field, admin, "36");
            http.perform(get("/api/pest/overview").header("Authorization", admin).param("fieldId", Long.toString(field)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.monitoringTrend.dailySeries.length()").value(14))
                    .andExpect(jsonPath("$.data.monitoringTrend.dailySeries[0].totalInstances").value(0))
                    .andExpect(jsonPath("$.data.monitoringTrend.outbreakWarning.active").value(true))
                    .andExpect(jsonPath("$.data.stats.annotated_box_count").value(2));
            http.perform(get("/api/pest/detections/spread-risk").header("Authorization", admin).param("fieldId", Long.toString(field)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.sectors[0].centerAngle").value(225.0))
                    .andExpect(jsonPath("$.data.sectors[0].radiusMeters").value(90));
            http.perform(get("/api/pest/detections/spread-risk").header("Authorization", operator).param("fieldId", Long.toString(field)))
                    .andExpect(status().isForbidden());

            trap = jdbc.queryForObject("""
                    INSERT INTO patrol_device(device_sn,device_name,device_type,field_id,longitude,latitude)
                    VALUES (?,'虫情抓拍','insect_light',?,118,36) RETURNING id
                    """, Long.class, UUID.randomUUID().toString(), field);
            Path snapshots = Files.createDirectories(imageRoot.resolve("iot-snapshots"));
            Files.write(snapshots.resolve(trap+".jpg"), new byte[]{1,2,3});
            http.perform(post("/api/pest/detect/iot-snapshot").header("Authorization", admin)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("fieldId",field,"deviceId",trap))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.source").value("iot_trap"))
                    .andExpect(jsonPath("$.data.simulated").value(false));
            var request = post("/api/pest/detect/iot-snapshot").header("Authorization", admin)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                            "fieldId", field, "deviceId", trap, "demoSample", "leaf_spot")));
            long demo = json.readTree(http.perform(request).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.locationLat").value(36.0)).andReturn().getResponse().getContentAsByteArray())
                    .path("data").required("id").asLong();
            http.perform(get("/api/pest/detections/{id}/heatmap", demo).header("Authorization", admin)).andExpect(status().isOk());
            http.perform(delete("/api/pest/detections/simulated").param("fieldId", Long.toString(field))
                    .header("Authorization", admin)).andExpect(status().isOk());
            assertThat(imageRoot.resolve("pest/heatmaps/"+demo+".png")).doesNotExist();
            http.perform(delete("/api/pest/detections/{id}", primary).header("Authorization", admin)).andExpect(status().isOk());
            assertThat(imageRoot.resolve("pest/heatmaps/"+primary+".png")).doesNotExist();
        } finally {
            boxes = A;
            jdbc.update("DELETE FROM pest_detection WHERE field_id IN (?,?)", field, other);
            if (trap != null) jdbc.update("DELETE FROM patrol_device WHERE id=?", trap);
            jdbc.update("DELETE FROM auth_refresh_session WHERE user_id IN (SELECT id FROM sys_user WHERE username IN (?,?))", adminName, operatorName);
            jdbc.update("DELETE FROM sys_user WHERE username IN (?,?)", adminName, operatorName);
            jdbc.update("DELETE FROM field WHERE id IN (?,?)", field, other);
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

    @Test
    void freezesCaptureSnapshotPersistsInferenceAndFallsBackWithoutLosingStrongSignal() throws Exception {
        long field = field();
        String operator = UUID.randomUUID().toString();
        var capture = java.time.Instant.now().minusSeconds(60);
        long device = jdbc.queryForObject("""
                INSERT INTO patrol_device(device_sn,device_name,device_type,field_id,online,access_mode,latest_metrics)
                VALUES (?,'叶湿测试','leaf_sensor',?,true,'real',CAST(? AS jsonb)) RETURNING id
                """, Long.class, UUID.randomUUID().toString(), field, """
                {"leaf_wetness_pct":{"value":82,"timestamp":"%s","quality":"good"},
                 "spore_count":{"value":20,"timestamp":"%s","quality":"good"}}
                """.formatted(capture.minusSeconds(300), capture.plusSeconds(10)));
        try {
            jdbc.update("UPDATE field SET sow_date=current_date-10 WHERE id=?", field);
            String authorization = token(operator, "OPERATOR", field);
            var image = new MockMultipartFile("file", "peanut.jpg", "image/jpeg", new byte[]{1,2,3});
            var upload = multipart("/api/pest/detect/upload").file(image)
                    .param("fieldId", Long.toString(field)).param("capturedAt", capture.toString())
                    .header("Authorization", authorization);
            boxes = A.replace("叶斑病", "锈病");
            fusionOffline = false;
            var saved = json.readTree(http.perform(upload).andExpect(status().isOk()).andReturn()
                    .getResponse().getContentAsByteArray()).path("data");
            long id = saved.required("id").asLong();
            JsonNode sent = json.readTree(fusionInput);
            assertThat(sent.size()).isEqualTo(3);
            var env = sent.required("envSnapshot");
            assertThat(env.path("capturedAt").asText()).isEqualTo(capture.toString());
            assertThat(env.path("growthStage").asText()).isEqualTo("出苗期");
            assertThat(env.path("leafWetnessPct").asDouble()).isEqualTo(82);
            assertThat(env.path("sensorAgeMinutes").path("leafWetnessPct").asDouble())
                    .isCloseTo(5, org.assertj.core.data.Offset.offset(.02));
            assertThat(env.path("missingFlags").path("sporeCount").asBoolean()).isTrue();
            assertThat(sent.toString()).doesNotContain("expert_status", "expertPestName");

            jdbc.update("UPDATE field SET sow_date=current_date-90 WHERE id=?", field);
            jdbc.update("UPDATE patrol_device SET latest_metrics='{}' WHERE id=?", device);
            http.perform(get("/api/pest/detections/" + id).header("Authorization", authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.envSnapshot.growthStage").value("出苗期"))
                    .andExpect(jsonPath("$.data.envSnapshot.leafWetnessPct").value(82.0))
                    .andExpect(jsonPath("$.data.fusionResult.fusionMode").value("bayesian_prior"))
                    .andExpect(jsonPath("$.data.inferenceEngine").value("onnxruntime"))
                    .andExpect(jsonPath("$.data.inferenceMs").value(123))
                    .andExpect(jsonPath("$.data.slicingTiles").value(3))
                    .andExpect(jsonPath("$.data.suspectedDetections[0].confidence").value(0.35))
                    .andExpect(jsonPath("$.data.imagePhash").value("0123456789abcdef"))
                    .andExpect(jsonPath("$.data.ttaDisagreement").value(0.1));

            fusionOffline = true;
            jdbc.update("UPDATE field SET sow_date=current_date-10 WHERE id=?", field);
            long fallback = upload(field, authorization, null).required("id").asLong();
            http.perform(get("/api/pest/detections/" + fallback).header("Authorization", authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.fusionResult.fallback").value(true))
                    .andExpect(jsonPath("$.data.fusionResult.agronomicConflict").value(true))
                    .andExpect(jsonPath("$.data.fusionResult.needsReview").value(true))
                    .andExpect(jsonPath("$.data.fusionResult.candidates[0].fusedConf").value(0.91))
                    .andExpect(jsonPath("$.data.detection.detections[0].name").value("锈病"));

            var video = new MockMultipartFile("file", "patrol.mp4", "video/mp4", new byte[]{1,2,3});
            var videoRow = json.readTree(http.perform(multipart("/api/pest/detect/video").file(video)
                    .param("fieldId", Long.toString(field)).header("Authorization", authorization))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
            assertThat(videoRow.path("source").asText()).isEqualTo("video_patrol");
            http.perform(get("/api/pest/detections/" + videoRow.path("id").asLong()).header("Authorization", authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.videoSummary.sampledFrames").value(3));

            jdbc.update("UPDATE patrol_device SET device_type='insect_light' WHERE id=?", device);
            var trapRow = json.readTree(http.perform(multipart("/api/pest/detect/trap").file(image)
                    .param("fieldId", Long.toString(field)).param("deviceId", Long.toString(device))
                    .header("Authorization", authorization)).andExpect(status().isOk()).andReturn()
                    .getResponse().getContentAsByteArray()).path("data");
            assertThat(trapRow.path("source").asText()).isEqualTo("iot_trap");
            http.perform(get("/api/pest/detections/" + trapRow.path("id").asLong()).header("Authorization", authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.deviceId").value(device));
        } finally {
            boxes = A;
            fusionOffline = false;
            withExif = false;
            jdbc.update("DELETE FROM pest_detection WHERE field_id=?", field);
            jdbc.update("DELETE FROM patrol_device WHERE id=?", device);
            jdbc.update("DELETE FROM auth_refresh_session WHERE user_id=(SELECT id FROM sys_user WHERE username=?)", operator);
            jdbc.update("DELETE FROM sys_user WHERE username=?", operator);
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
