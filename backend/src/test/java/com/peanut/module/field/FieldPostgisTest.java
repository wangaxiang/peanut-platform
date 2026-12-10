package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

// Enable only with a disposable database that has both PostGIS and pgvector installed.
@EnabledIfEnvironmentVariable(named = "PEANUT_TEST_POSTGIS", matches = "true")
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class FieldPostgisTest {
    @Autowired
    private MockMvc http;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper json;

    @Test
    void measuresAndRecalculatesAreaThroughTheFieldApi() throws Exception {
        ObjectNode request = fieldRequest("东区3号田", "花育25号", 100);
        String body = http.perform(post("/api/fields").contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.name").value("东区3号田"))
                .andExpect(jsonPath("$.data.geometry.type").value("Polygon"))
                .andExpect(jsonPath("$.data.areaMu", closeTo(15.0, 0.1)))
                .andExpect(jsonPath("$.data.currentGrowthStage").value("未播种"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        long id = json.readTree(body).path("data").path("id").asLong();

        request.put("geometry", projectedRectangle(200));
        http.perform(put("/api/fields/{id}", id).contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.areaMu", closeTo(30.0, 0.1)));

        http.perform(get("/api/fields/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.areaMu", closeTo(30.0, 0.1)));
    }

    @Test
    void searchesNameAndVarietyWithPaginationAndProvidesAreaStatistics() throws Exception {
        createField("东区3号田", "花育25号", 100);
        createField("西区1号田", "花育25号", 100);
        createField("南区2号田", "花育22号", 200);

        http.perform(get("/api/fields").param("keyword", "花育25").param("size", "1")
                        .param("page", "1").param("sort", "id,asc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.content[0].name").value("西区1号田"));
        http.perform(get("/api/fields").param("keyword", "东区"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].name").value("东区3号田"));
        http.perform(get("/api/fields/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(3))
                .andExpect(jsonPath("$.data.totalAreaMu", closeTo(60.0, 0.1)))
                .andExpect(jsonPath("$.data.varietyStats[?(@.variety == '花育22号')].count", org.hamcrest.Matchers.contains(1)))
                .andExpect(jsonPath("$.data.varietyStats[?(@.variety == '花育25号')].count", org.hamcrest.Matchers.contains(2)));
    }

    @Test
    void computesGeographicAreaOutsideUtmZone50() throws Exception {
        var body = json.createObjectNode().put("name", "西部面积校验").put("geometry", """
                {"type":"Polygon","coordinates":[[[87.6,43.8],[87.604,43.8],[87.604,43.803],
                [87.6,43.803],[87.6,43.8]]]}
                """);
        http.perform(post("/api/fields").contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.areaMu", closeTo(160.94, 0.01)));
    }

    @Test
    void deletesFarmEventsAndPatrolTasksAlongWithTheirField() throws Exception {
        long id = createField("待删除地块", "花育25号", 100);
        http.perform(post("/api/fields/{id}/events", id).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"eventType":"sow","eventDate":"2026-05-01","remark":"试播"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fieldId").value(id));
        http.perform(get("/api/fields/{id}/events", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].eventType").value("sow"));

        Long taskId = jdbc.queryForObject(
                "INSERT INTO patrol_task (field_id, task_name) VALUES (?, '测试巡田') RETURNING id", Long.class, id);
        jdbc.update("INSERT INTO patrol_flight (task_id, field_id) VALUES (?, ?)", taskId, id);

        long qaId=jdbc.queryForObject("INSERT INTO qa_log(question,answer,field_id) VALUES ('问题','答案',?) RETURNING id",Long.class,id);
        jdbc.update("INSERT INTO pest_detection(field_id,source,image_url,detections) VALUES (?,'manual_upload','test','[]')",id);
        jdbc.update("INSERT INTO prescription_map(field_id,map_type,zones) VALUES (?,'spray','{}')",id);
        long irrigationField=createField("灌溉设备测试地块","花育25号",120);
        long irrigation=jdbc.queryForObject("INSERT INTO irrigation_device(field_id,device_sn) VALUES (?,'FK-V12') RETURNING id",
                Long.class,irrigationField);
        jdbc.update("INSERT INTO irrigation_task(field_id,device_id,zone_ids,trigger_type) VALUES (?,?,ARRAY[1],'manual')",id,irrigation);

        http.perform(delete("/api/fields/{id}", id)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT field_id FROM qa_log WHERE id=?",Long.class,qaId)).isNull();
        assertThat(jdbc.queryForObject("SELECT answer FROM qa_log WHERE id=?",String.class,qaId)).isEqualTo("答案");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pest_detection WHERE field_id=?",Long.class,id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM prescription_map WHERE field_id=?",Long.class,id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM irrigation_task WHERE field_id=?",Long.class,id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM irrigation_device WHERE id=?",Long.class,irrigation)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM farm_event WHERE field_id = ?", Long.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM patrol_task WHERE field_id = ?", Long.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM patrol_flight WHERE field_id = ?", Long.class, id)).isZero();
        http.perform(get("/api/fields/{id}/events", id))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    void rejectsGeometryObjectsAndValidatesThePolygonInsideAString() throws Exception {
        ObjectNode request = fieldRequest("田块", "花育25号", 100);
        request.set("geometry", json.readTree(projectedRectangle(100)));
        http.perform(post("/api/fields").contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));

        request.put("geometry", """
                {"type":"Polygon","coordinates":[[[115,36],[116,37],[115,37],[116,36],[115,36]]]}
                """);
        http.perform(post("/api/fields").contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.msg", containsString("边界线有交叉")));

        request.put("geometry", """
                {"type":"Polygon","coordinates":[[[115,36],[116,36],[116,37],[115,37]]]}
                """);
        http.perform(post("/api/fields").contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.msg", containsString("边界没有闭合")));
    }

    @Test
    void keepsStoredFarmEventTypesAndPaginatesNewestFirst() throws Exception {
        long id = createField("农事测试田", "花育25号", 100);
        jdbc.update("""
                INSERT INTO farm_event (field_id, event_type, event_date) VALUES (?, 'sow', DATE '2026-05-02')
                """, id);

        http.perform(post("/api/fields/{id}/events", id).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"eventType":"fertilize","eventDate":"2026-06-02","amount":12.5,"unit":"kg"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventType").value("fertilize"))
                .andExpect(jsonPath("$.data.amount").value(12.5));
        assertThat(jdbc.queryForObject("""
                SELECT event_type FROM farm_event WHERE field_id = ? AND event_date = DATE '2026-06-02'
                """, String.class, id)).isEqualTo("fertilize");
        http.perform(get("/api/fields/{id}/events", id).param("page", "0").param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.content[0].eventType").value("fertilize"));
        http.perform(get("/api/fields/{id}/events", id).param("page", "1").param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].eventType").value("sow"));
    }

    @Test
    void rejectsUnknownFarmEventTypesAndAmountsWithoutUnits() throws Exception {
        long id = createField("农事校验田", "花育25号", 100);
        http.perform(post("/api/fields/{id}/events", id).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"eventType":"unknown","eventDate":"2026-06-02"}
                                """))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
        http.perform(post("/api/fields/{id}/events", id).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"eventType":"irrigate","eventDate":"2026-06-02","amount":7.5}
                                """))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void appliesTheFullSchemaAndReportsHealthy() throws Exception {
        assertThat(jdbc.queryForObject("""
                SELECT success FROM flyway_schema_history WHERE version = '1'
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForList("""
                SELECT tablename FROM pg_tables WHERE schemaname = 'public'
                """, String.class)).contains("field", "farm_event", "patrol_task", "patrol_flight",
                "pest_detection", "prescription_map", "irrigation_device", "irrigation_task",
                "knowledge_chunk", "qa_log");
        assertThat(jdbc.queryForList("""
                SELECT indexname FROM pg_indexes WHERE schemaname = 'public'
                """, String.class)).contains("idx_field_geometry", "idx_pest_field", "idx_knowledge_embedding");
        http.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void backfillsSowingDateAndRestrictsEventEditsToTheOwningField() throws Exception {
        long field = createField("播种回填", "花育", 100);
        long other = createField("另一地块", "花育", 100);
        String request = "{\"eventType\":\"sow\",\"eventDate\":\"2026-05-03\"}";
        var created = http.perform(post("/api/fields/{id}/events", field)
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andReturn();
        long event = json.readTree(created.getResponse().getContentAsString()).path("data").path("id").asLong();
        http.perform(get("/api/fields/{id}", field)).andExpect(jsonPath("$.data.sowDate").value("2026-05-03"));
        http.perform(put("/api/fields/{id}/events/{eventId}", other, event)
                .contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isNotFound());
        http.perform(put("/api/fields/{id}/events/{eventId}", field, event)
                .contentType(MediaType.APPLICATION_JSON).content(request.replace("sow", "fertilize")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.eventType").value("fertilize"));
        http.perform(get("/api/fields/{id}", field)).andExpect(jsonPath("$.data.sowDate").doesNotExist());
        http.perform(delete("/api/fields/{id}/events/{eventId}", other, event)).andExpect(status().isNotFound());
        http.perform(delete("/api/fields/{id}/events/{eventId}", field, event)).andExpect(status().isOk());
        http.perform(get("/api/fields/{id}/events", field)).andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test
    void closesTheCropOnlyForHarvestInTheCurrentSowingCycle() throws Exception {
        long field=createField("收获测试", "花育25号",100);
        http.perform(post("/api/fields/{id}/events",field).contentType(MediaType.APPLICATION_JSON)
                .content("{\"eventType\":\"sow\",\"eventDate\":\"2025-05-03\"}")).andExpect(status().isOk());
        jdbc.update("INSERT INTO farm_event(field_id,event_type,event_date) VALUES (?, 'harvest', DATE '2025-05-01')",field);
        http.perform(get("/api/fields/{id}",field)).andExpect(jsonPath("$.data.currentGrowthStage").value("收获期"));
        jdbc.update("INSERT INTO farm_event(field_id,event_type,event_date) VALUES (?, 'harvest', DATE '2025-09-01')",field);
        http.perform(get("/api/fields/{id}",field))
                .andExpect(jsonPath("$.data.currentGrowthStage").value("已收获/休耕"))
                .andExpect(jsonPath("$.data.daysAfterSow").value(121));
    }

    @Test
    void refusesToDeleteAFieldWithDevicesFromBothRegistries() throws Exception {
        long id = createField("有绑定设备的测试地块", "花育25号", 100);
        jdbc.update("INSERT INTO patrol_device(device_type, device_sn, device_name, field_id) VALUES ('sensor', ?, '试验探头', ?)",
                "test-patrol-" + id, id);
        jdbc.update("INSERT INTO irrigation_device(field_id, device_sn) VALUES (?, ?)", id, "test-irrigation-" + id);

        http.perform(delete("/api/fields/{id}", id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.msg").value("该地块已绑定 2 台设备，请先解绑或迁移后再删除"));
        http.perform(get("/api/fields/{id}", id)).andExpect(status().isOk());
    }

    @Test
    void cachesThreeDisplayedWeatherDaysAndBuildsFarmTips() throws Exception {
        long id=createField("天气缓存测试地块","花育25号",100);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/forecast",exchange->{
            calls.incrementAndGet();
            var body="""
                    {"current":{"time":"2026-12-03T14:00","temperature_2m":25,"relative_humidity_2m":68,"weather_code":0},
                     "hourly":{"time":["2026-12-03T13:00","2026-12-03T15:00"],"temperature_2m":[8,25],
                               "weather_code":[61,0],"precipitation":[20,0],"wind_speed_10m":[21,7]},
                     "daily":{"time":["2026-12-03","2026-12-04","2026-12-05","2026-12-06","2026-12-07","2026-12-08"],
                              "weather_code":[0,61,61,0,1,1],"temperature_2m_max":[25,25,27,36,30,28],
                              "temperature_2m_min":[16,18,19,26,20,19],"precipitation_probability_max":[0,90,95,5,5,null],
                              "precipitation_sum":[0,6,5,0,0,0],"wind_speed_10m_max":[12,23,10,11,13,14]}}
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);
            try(var response=exchange.getResponseBody()) { response.write(body); }
        });
        server.start();
        try {
            var clock=java.time.Clock.fixed(java.time.Instant.parse("2026-12-03T06:15:00Z"),java.time.ZoneOffset.UTC);
            var weather=new FieldWeather(org.mockito.Mockito.mock(com.peanut.module.iot.AgronomyTelemetry.class),
                    org.springframework.jdbc.core.simple.JdbcClient.create(jdbc),clock,
                    "http://127.0.0.1:"+server.getAddress().getPort());
            assertThat(weather.current(id).value()).isEqualTo(25);
            assertThat(weather.current(id).humidityPct()).isEqualTo(68);
            var forecast=weather.daily(id,"收获期",52.0);
            assertThat(forecast.days()).hasSize(3);
            assertThat(forecast.days().getFirst().date()).isEqualTo(java.time.LocalDate.of(2026,12,3));
            assertThat(forecast.days().getFirst().precipitationMm()).isZero();
            assertThat(forecast.tips()).anyMatch(tip->tip.contains("霉变"));
            assertThat(calls.get()).isOne();
        } finally {
            server.stop(0);
        }
    }

    private long createField(String name, String variety, int widthMeters) throws Exception {
        String body = http.perform(post("/api/fields").contentType(MediaType.APPLICATION_JSON)
                        .content(fieldRequest(name, variety, widthMeters).toString()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        return json.readTree(body).path("data").path("id").asLong();
    }

    private ObjectNode fieldRequest(String name, String variety, int widthMeters) throws Exception {
        ObjectNode request = json.createObjectNode().put("name", name).put("variety", variety);
        request.put("geometry", projectedRectangle(widthMeters));
        return request;
    }

    private String projectedRectangle(int widthMeters) {
        return jdbc.queryForObject("""
                SELECT ST_AsGeoJSON(ST_Transform(ST_MakeEnvelope(375000, 4000000, 375000 + ?, 4000100, 32650), 4326))
                """, String.class, widthMeters);
    }
}
