package com.peanut.module.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import java.nio.file.Files;
import java.nio.charset.Charset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@EnabledIfEnvironmentVariable(named = "PEANUT_TEST_POSTGIS", matches = "true")
@SpringBootTest(properties = "knowledge.admin-token=knowledge-test-token")
@AutoConfigureMockMvc
@Transactional
class KnowledgePostgisTest {
    private static final String ADMIN = "X-Knowledge-Admin-Token";
    private static final String TOKEN = "knowledge-test-token";

    @Autowired
    private MockMvc http;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private GrowthReportJob reports;
    @Autowired
    private GrowthReportService reportService;
    @MockBean
    private KnowledgeModelClient model;
    @Autowired
    private FieldQuestionContext fieldContext;

    @Test
    void attributesLatestSoilRecordAndFiltersRejectedPestFindings() {
        long field=addField(LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(40));
        jdbc.update("""
                INSERT INTO patrol_device(device_type,device_sn,device_name,field_id,latest_metrics)
                VALUES ('soil_multi_sensor',?,'QA 墒情站',?,
                  jsonb_build_object('soil_temp_c',jsonb_build_object('value',22.7,'quality','good',
                    'timestamp',(now()-interval '30 hours')::text)))
                ""","qa-"+java.util.UUID.randomUUID(),field);
        jdbc.update("""
                INSERT INTO pest_detection(field_id,source,image_url,detections,expert_status,expert_pest_name)
                VALUES (?,'manual_upload','qa-confirmed','[{"name":"模型病名"}]','revised','专家病名'),
                       (?,'manual_upload','qa-rejected','[{"name":"误报病名"}]','rejected',null)
                """,field,field);
        var result=json.valueToTree(fieldContext.load(field));
        var soil=result.path("近7天土壤温度").get(0);
        assertThat(soil.path("最新读数").asDouble()).isEqualTo(22.7);
        assertThat(soil.path("时间").asText()).isNotEqualTo("暂无");
        assertThat(soil.path("近24小时").asText()).isEqualTo("暂无");
        assertThat(result.path("近期病虫害检出").toString()).contains("专家病名","revised")
                .doesNotContain("误报病名","模型病名");
    }

    @Test
    void groupsUnlinkedTurnsAndKeepsThemPrivateToTheirOwner() throws Exception {
        String attribute=com.peanut.module.auth.AuthHttp.class.getName()+".user";
        var owner=sessionUser();
        var other=sessionUser();
        var sessionId=java.util.UUID.randomUUID();
        when(model.answer(any(),any())).thenReturn(new KnowledgeModels.ModelAnswer("先复核地块。",List.of(),false,false));
        long id=0;
        for(String question:List.of("先查播期","继续查品种")) {
            var response=http.perform(post("/api/knowledge/qa").requestAttr(attribute,owner)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.createObjectNode().put("question",question).put("sessionId",sessionId.toString()).toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.sessionId").value(sessionId.toString())).andReturn();
            id=json.readTree(response.getResponse().getContentAsString()).path("data").path("id").asLong();
        }
        http.perform(get("/api/knowledge/qa/history").param("grouped","true").param("unlinked","true").requestAttr(attribute,owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1));
        http.perform(get("/api/knowledge/qa/history").param("sessionId",sessionId.toString()).requestAttr(attribute,owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(2));
        http.perform(get("/api/knowledge/qa/history").param("sessionId",sessionId.toString()).requestAttr(attribute,other))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
        http.perform(delete("/api/knowledge/qa/history/{id}",id).requestAttr(attribute,other)).andExpect(status().isNotFound());
        http.perform(delete("/api/knowledge/qa/history/{id}",id).requestAttr(attribute,owner)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM qa_log WHERE session_id=?",Long.class,sessionId)).isZero();
    }

    @Test
    void togglesDocumentsAndChunksAndRemovesOrphanedDocument() throws Exception {
        long doc=jdbc.queryForObject("INSERT INTO knowledge_document(title,format) VALUES ('启停测试','manual') RETURNING id",Long.class);
        long chunk=jdbc.queryForObject("INSERT INTO knowledge_chunk(document_id,source_title,content) VALUES (?,'启停测试','保留原文') RETURNING id",Long.class,doc);
        http.perform(put("/api/knowledge/documents/{id}/enabled",doc).header(ADMIN,TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")).andExpect(status().isOk());
        http.perform(put("/api/knowledge/chunks/{id}/enabled",chunk).header(ADMIN,TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT enabled FROM knowledge_document WHERE id=?",Boolean.class,doc)).isFalse();
        http.perform(get("/api/knowledge/citations/{id}",chunk)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false)).andExpect(jsonPath("$.data.content").value("保留原文"));
        http.perform(delete("/api/knowledge/chunks/{id}",chunk).header(ADMIN,TOKEN)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document WHERE id=?",Long.class,doc)).isZero();
    }

    private com.peanut.module.auth.AuthService.User sessionUser() {
        String name="qa-"+java.util.UUID.randomUUID();
        long id=jdbc.queryForObject("INSERT INTO sys_user(username,password_hash,role,field_ids) VALUES (?,?,'VIEWER',ARRAY[1]::bigint[]) RETURNING id",
                Long.class,name,"unused");
        return new com.peanut.module.auth.AuthService.User(id,name,"VIEWER",List.of(1L));
    }

    @Test
    void recordsQuestionAndResolvesTitlesForTheSelectedField() throws Exception {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        long fieldId = addField(date.minusDays(35));
        long chunkId = exampleChunk("花针期管理手册");
        when(model.answer(any(), any())).thenReturn(new KnowledgeModels.ModelAnswer("关注土壤水分。", List.of(chunkId), false));

        http.perform(post("/api/knowledge/qa").contentType(MediaType.APPLICATION_JSON)
                        .content(json.createObjectNode().put("question", "花针期需要注意什么？")
                                .put("fieldId", fieldId).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sources[0].sourceTitle").value("花针期管理手册"));
        http.perform(get("/api/knowledge/qa/history").param("fieldId", Long.toString(fieldId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].fieldId").value(fieldId))
                .andExpect(jsonPath("$.data.content[0].answer").value("关注土壤水分。"));
        assertThat(jdbc.queryForObject("SELECT field_id FROM qa_log WHERE field_id = ?", Long.class, fieldId))
                .isEqualTo(fieldId);
    }

    @Test
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void streamsAndPersistsOneAnswerThatCanBeSearchedAndDeleted() throws Exception {
        String prompt="流式测试-"+java.util.UUID.randomUUID();
        when(model.stream(any(),any(),any())).thenAnswer(call -> {
            java.util.function.BiConsumer<String,com.fasterxml.jackson.databind.JsonNode> events=call.getArgument(2);
            events.accept("stage",json.createObjectNode().put("phase","retrieved").put("hits",2));
            events.accept("delta",json.createObjectNode().put("text","先复核墒情。"));
            return new KnowledgeModels.ModelAnswer("先复核墒情。",List.of(),true);
        });
        try {
            var result=http.perform(post("/api/knowledge/qa/stream").contentType(MediaType.APPLICATION_JSON)
                            .content(json.createObjectNode().put("question",prompt).toString()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted())
                    .andReturn();
            String stream=http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(result))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(stream).containsSubsequence("event:stage","event:stage","event:delta","event:sources","event:done");
            assertThat(stream).contains("\"truncated\":true");
            long id=jdbc.queryForObject("SELECT id FROM qa_log WHERE question=?",Long.class,prompt);
            http.perform(get("/api/knowledge/qa/history").param("keyword",prompt)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.totalElements").value(1));
            http.perform(delete("/api/knowledge/qa/history/{id}",id)).andExpect(status().isOk());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM qa_log WHERE id=?",Long.class,id)).isZero();
        } finally {
            jdbc.update("DELETE FROM qa_log WHERE question=?",prompt);
        }
    }

    @Test
    void validatesAdminAccessAndReportsCsvFailuresPerRow() throws Exception {
        when(model.embed(any())).thenAnswer(call -> {
            KnowledgeModels.ChunkRequest chunk = call.getArgument(0);
            return exampleChunk(chunk.sourceTitle());
        });
        byte[] bytes = """
                sourceTitle,content,category,variety,growthStage
                花针手册,"田间水分,需观察",栽培,花育25号,花针期
                空资料,,栽培,,
                播种手册,播前准备,栽培,,播种
                """.getBytes(StandardCharsets.UTF_8);
        MockMultipartFile csv = new MockMultipartFile("file", "knowledge.csv", "text/csv", bytes);
        http.perform(multipart("/api/knowledge/chunks/import").file(csv))
                .andExpect(status().isUnauthorized());
        http.perform(multipart("/api/knowledge/chunks/import").file(csv).header(ADMIN, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.successCount").value(2))
                .andExpect(jsonPath("$.data.failureCount").value(1))
                .andExpect(jsonPath("$.data.failures[0].row").value(3));
        http.perform(get("/api/knowledge/chunks").header(ADMIN, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].sourceTitle").value("播种手册"));
    }

    @Test
    void filtersChunksAndResolvesCompleteCitationText() throws Exception {
        long id = jdbc.queryForObject("""
                INSERT INTO knowledge_chunk(source_title,content,metadata)
                VALUES ('检索样例','完整的花针管理原文。','{"category":"专项栽培","variety":"试验花育","growthStage":"花针期"}')
                RETURNING id
                """, Long.class);
        http.perform(get("/api/knowledge/chunks").header(ADMIN, TOKEN).param("keyword", "管理")
                        .param("category", "专项栽培").param("variety", "试验花育").param("growthStage", "花针"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].id").value(id));
        http.perform(get("/api/knowledge/citations/{id}", id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content").value("完整的花针管理原文。"));
        http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/knowledge/chunks/{id}", id)
                        .header(ADMIN, TOKEN)).andExpect(status().isOk());
        http.perform(get("/api/knowledge/citations/{id}", id)).andExpect(status().isNotFound());
    }

    @Test
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void filtersAndDeletesDocumentBatchAtomically() throws Exception {
        String title="文档批量测试-"+java.util.UUID.randomUUID();
        long pdf=jdbc.queryForObject("INSERT INTO knowledge_document(title,format) VALUES (?,'pdf') RETURNING id",
                Long.class,title+" PDF");
        long manual=jdbc.queryForObject("INSERT INTO knowledge_document(title,format) VALUES (?,'manual') RETURNING id",
                Long.class,title+" 手录");
        try {
            for (long id : List.of(pdf,manual)) {
                jdbc.update("""
                        INSERT INTO knowledge_chunk(document_id,source_title,content,metadata)
                        VALUES (?,?,?,'{"category":"栽培技术","growthStage":"苗期"}')
                        """,id,title,title+id);
            }
            http.perform(get("/api/knowledge/documents").header(ADMIN,TOKEN).param("keyword",title)
                            .param("category","栽培技术").param("format","pdf"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                    .andExpect(jsonPath("$.data.content[0].id").value(pdf));
            http.perform(post("/api/knowledge/documents/batch-delete").header(ADMIN,TOKEN)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":["+pdf+",9223372036854775807]}"))
                    .andExpect(status().isNotFound());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_document WHERE id=?",Long.class,pdf)).isOne();
            http.perform(post("/api/knowledge/documents/batch-delete").header(ADMIN,TOKEN)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":["+pdf+","+manual+"]}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(2));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk WHERE document_id IN (?,?)",Long.class,pdf,manual))
                    .isZero();
        } finally {
            jdbc.update("DELETE FROM knowledge_document WHERE id IN (?,?)",pdf,manual);
        }
    }

    @Test
    void scheduledReportUsesExistingDataAndProducesPdf() throws Exception {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        long fieldId = addField(date.minusDays(35));
        jdbc.update("""
                INSERT INTO farm_event (field_id, event_type, event_date, amount, unit, remark)
                VALUES (?, 'fertilize', ?, 12.5, 'kg', '样例施肥')
                """, fieldId, date);

        reports.generate(date);
        String url = jdbc.queryForObject("SELECT pdf_url FROM growth_report WHERE field_id = ?",
                String.class, fieldId);
        assertThat(url).contains("/api/reports/growth/" + fieldId + "/pdf");
        byte[] pdf = http.perform(get("/api/reports/growth/{id}/pdf", fieldId).param("date", date.toString()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (var document = Loader.loadPDF(pdf)) {
            assertThat(new PDFTextStripper().getText(document)).contains("样例施肥", "相对田间持水量", "最新 NDVI 均值");
        }
    }

    @Test
    void uploadsPdfAndDeliversASignedLinkWithRetryAndDeduplication() throws Exception {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        long fieldId = addField(date.minusDays(35));
        var report = reportService.generate(fieldId, date);
        byte[] pdf = reportService.download(fieldId, date);
        String key = "reports/" + fieldId + "/" + date + ".pdf";
        var upload = new AtomicReference<byte[]>();
        var signature = new AtomicReference<String>();
        var notification = new AtomicReference<byte[]>();
        var idempotency = new AtomicReference<String>();
        var deliveries = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/notify", request -> {
            try (request) {
                notification.set(request.getRequestBody().readAllBytes());
                idempotency.set(request.getRequestHeaders().getFirst("Idempotency-Key"));
                request.sendResponseHeaders(deliveries.incrementAndGet() == 1 ? 503 : 204, -1);
            }
        });
        server.createContext("/", request -> {
            try (request) {
                if (request.getRequestMethod().equals("PUT")) {
                    upload.set(request.getRequestBody().readAllBytes());
                    signature.set(request.getRequestHeaders().getFirst("Authorization"));
                    request.getResponseHeaders().add("ETag", "\"" + java.util.HexFormat.of().formatHex(
                            java.security.MessageDigest.getInstance("MD5").digest(upload.get())) + "\"");
                    request.sendResponseHeaders(200, -1);
                } else {
                    byte[] object = upload.get();
                    request.getResponseHeaders().add("Content-Type", "application/pdf");
                    request.sendResponseHeaders(200, object.length);
                    request.getResponseBody().write(object);
                }
            } catch (java.security.NoSuchAlgorithmException error) {
                throw new java.io.IOException(error);
            }
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var storage = new GrowthReportStorage("unused", endpoint, "cn-hangzhou", "report-test",
                "local-test-key", "local-test-secret");
        try {
            storage.save(key, pdf);
            assertThat(upload.get()).isEqualTo(pdf);
            assertThat(signature.get()).startsWith("OSS4-HMAC-SHA256");
            var notifier = new GrowthReportNotifier(new NamedParameterJdbcTemplate(jdbc), storage,
                    endpoint + "/notify", "", "");
            assertThatThrownBy(() -> notifier.deliver(report)).hasMessage("Report notification returned HTTP 503");
            notifier.deliver(report);
            notifier.deliver(report);
            assertThat(deliveries.get()).isEqualTo(2);
            assertThat(idempotency.get()).isEqualTo("growth-report-" + fieldId + "-" + date);
            var message = json.readTree(notification.get());
            assertThat(message.path("fieldId").asLong()).isEqualTo(fieldId);
            assertThat(message.path("reportDate").asText()).isEqualTo(date.toString());
            var url = URI.create(message.path("pdfUrl").asText());
            assertThat(url.getPath()).endsWith("/" + key);
            assertThat(url.getQuery()).contains("x-oss-signature-version=OSS4-HMAC-SHA256", "x-oss-expires=");
            var download = HttpClient.newHttpClient().send(HttpRequest.newBuilder(url).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(download.statusCode()).isEqualTo(200);
            assertThat(download.body()).isEqualTo(pdf);
        } finally {
            storage.close();
            server.stop(0);
        }
    }

    @Test
    void importsPdfAndZipDocumentsAndReportsUnreadableEntries() throws Exception {
        stubVectors();
        doAnswer(call -> {
            Files.writeString(call.getArgument(1), "Peanut growth field guide");
            return null;
        }).when(model).extract(any(), any(), any());

        MockMultipartFile pdf = new MockMultipartFile("file", "field-guide.pdf", "application/pdf", pdfWithText());
        http.perform(multipart("/api/knowledge/chunks/import/file").file(pdf).header(ADMIN, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(1));
        assertThat(jdbc.queryForObject("SELECT content FROM knowledge_chunk WHERE source_title = 'Peanut growth field guide'",
                String.class)).contains("Peanut growth field guide");

        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("农技/田间管理.txt", "花针期关注土壤水分。".getBytes(StandardCharsets.UTF_8));
        entries.put("农技/作业计划.docx", wordWithText());
        entries.put("农技/资料.csv", """
                sourceTitle,content,category,variety,growthStage
                采收资料,查看田间成熟情况,栽培,,收获期
                """.getBytes(StandardCharsets.UTF_8));
        entries.put("农技/不可读.rar", new byte[]{1, 2, 3});
        MockMultipartFile archive = new MockMultipartFile("file", "资料.zip", "application/zip", zip(entries));

        http.perform(multipart("/api/knowledge/chunks/import/file").file(archive))
                .andExpect(status().isUnauthorized());
        http.perform(multipart("/api/knowledge/chunks/import/file").file(archive).header(ADMIN, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.successCount").value(3))
                .andExpect(jsonPath("$.data.failedFiles").value(1))
                .andExpect(jsonPath("$.data.files[3].name").value("资料.zip / 农技/不可读.rar"));
        assertThat(jdbc.queryForObject("""
                SELECT metadata->>'archiveEntry' FROM knowledge_chunk WHERE source_title = '花生苗期记录'
                """, String.class)).isEqualTo("农技/作业计划.docx");
        assertThat(jdbc.queryForObject("SELECT content FROM knowledge_chunk WHERE source_title = '花生苗期记录'",
                String.class)).contains("【资料：花生苗期记录｜章节：正文】", "花生苗期记录");
    }

    @Test
    void reportsScanWithNoRecognizableText() throws Exception {
        doAnswer(call -> { throw new IllegalArgumentException("OCR 未识别到文字"); })
                .when(model).extract(any(), any(), any());
        byte[] emptyPdf;
        try (var pdf = new PDDocument(); var buffer = new ByteArrayOutputStream()) {
            pdf.addPage(new PDPage());
            pdf.save(buffer);
            emptyPdf = buffer.toByteArray();
        }
        var file = new MockMultipartFile("file", "扫描件.pdf", "application/pdf", emptyPdf);
        http.perform(multipart("/api/knowledge/chunks/import/file").file(file).header(ADMIN, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.successCount").value(0))
                .andExpect(jsonPath("$.data.failedFiles").value(1))
                .andExpect(jsonPath("$.data.files[0].message", org.hamcrest.Matchers.containsString("OCR")));
    }


    @Test
    void importsMoreThanOneHundredPdfChunksInBatchesAndDeduplicatesByContent() throws Exception {
        String title = "试验花生多页管理手册";
        String extracted = title + "\n" + java.util.stream.IntStream.range(0, 210)
                .mapToObj(index -> "## 第 " + index + " 章\n" + ("编号 " + index + " 花育25号花针期进行灌溉管理。").repeat(30))
                .collect(java.util.stream.Collectors.joining("\n"));
        var batchSizes = new java.util.ArrayList<Integer>();
        when(model.vectors(any())).thenAnswer(call -> {
            List<String> input = call.getArgument(0);
            batchSizes.add(input.size());
            return input.stream().map(ignored -> vector()).toList();
        });
        doAnswer(call -> {
            Files.writeString(call.getArgument(1), extracted);
            return null;
        }).when(model).extract(any(), any(), any());
        var file = new MockMultipartFile("file", "大田手册.pdf", "application/pdf", pdfWithText());
        String response = http.perform(multipart("/api/knowledge/chunks/import/file").file(file).header(ADMIN, TOKEN))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        int chunks = json.readTree(response).path("data").path("successCount").asInt();
        assertThat(chunks).isGreaterThan(100);
        assertThat(batchSizes).hasSizeGreaterThan(5).allSatisfy(size -> assertThat(size).isBetween(1, 24));
        assertThat(batchSizes.stream().mapToInt(Integer::intValue).sum()).isEqualTo(chunks);

        http.perform(multipart("/api/knowledge/chunks/import/file").file(file).header(ADMIN, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(0));
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT content_hash) FROM knowledge_chunk WHERE source_title=?",
                Integer.class, title)).isEqualTo(chunks);
        assertThat(jdbc.queryForObject("SELECT metadata->>'variety' FROM knowledge_chunk WHERE source_title=? LIMIT 1",
                String.class, title)).isEqualTo("花育25号");
    }

    @Test
    void importsGbkAndExcelAndDeletesOnlyTheSelectedDocument() throws Exception {
        stubVectors();
        var text = new MockMultipartFile("file", "gbk.txt", "text/plain",
                "花生花针期水肥管理\n花育25号开花下针期根据墒情灌溉。".getBytes(Charset.forName("GBK")));
        http.perform(multipart("/api/knowledge/chunks/import/file").file(text).header(ADMIN, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(1));

        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("田间参数");
            var head = sheet.createRow(0);
            head.createCell(0).setCellValue("品种");
            head.createCell(1).setCellValue("行距");
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue("花育25号");
            row.createCell(1).setCellValue(30);
            workbook.write(bytes);
            var excel = new MockMultipartFile("file", "田间参数.xlsx", "application/octet-stream", bytes.toByteArray());
            http.perform(multipart("/api/knowledge/chunks/import/file").file(excel).header(ADMIN, TOKEN))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(1));
        }

        long documentId = jdbc.queryForObject("SELECT id FROM knowledge_document WHERE title='田间参数.xlsx'", Long.class);
        assertThat(jdbc.queryForObject("SELECT content FROM knowledge_chunk WHERE document_id=?", String.class, documentId))
                .contains("品种：花育25号；行距：30");
        http.perform(put("/api/knowledge/documents/{id}", documentId).header(ADMIN, TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"花生田间参数表\"}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT content FROM knowledge_chunk WHERE document_id=?", String.class, documentId))
                .startsWith("【资料：花生田间参数表｜章节：田间参数】");
        http.perform(delete("/api/knowledge/documents/{id}", documentId)).andExpect(status().isUnauthorized());
        http.perform(delete("/api/knowledge/documents/{id}", documentId).header(ADMIN, TOKEN)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk WHERE document_id=?", Integer.class, documentId))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk WHERE source_title='花生花针期水肥管理'",
                Integer.class)).isEqualTo(1);
    }

    private void stubVectors() {
        when(model.vectors(any())).thenAnswer(call -> {
            List<String> input = call.getArgument(0);
            return input.stream().map(ignored -> vector()).toList();
        });
    }

    private static String vector() {
        return "[1," + "0,".repeat(1534) + "0]";
    }

    private static byte[] pdfWithText() throws Exception {
        try (var pdf = new PDDocument(); var buffer = new ByteArrayOutputStream()) {
            var page = new PDPage();
            pdf.addPage(page);
            try (var text = new PDPageContentStream(pdf, page)) {
                text.beginText();
                text.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                text.newLineAtOffset(30, 750);
                text.showText("Peanut growth field guide");
                text.endText();
            }
            pdf.save(buffer);
            return buffer.toByteArray();
        }
    }

    private static byte[] wordWithText() throws Exception {
        try (var document = new org.apache.poi.xwpf.usermodel.XWPFDocument(); var bytes = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("花生苗期记录");
            document.write(bytes);
            return bytes.toByteArray();
        }
    }

    private static byte[] zip(Map<String, byte[]> entries) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(buffer)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return buffer.toByteArray();
    }


    private long exampleChunk(String title) {
        return jdbc.queryForObject("""
                INSERT INTO knowledge_chunk (source_title, content, embedding)
                VALUES (?, '花生管理资料', array_fill(1::real, ARRAY[1536])::vector)
                RETURNING id
                """, Long.class, title);
    }

    private long addField(LocalDate sowDate) {
        return jdbc.queryForObject("""
                INSERT INTO field (name, geometry, area_mu, variety, sow_date)
                VALUES ('东区报告验收田', ST_MakeEnvelope(115.60, 36.13, 115.61, 36.14, 4326), 12.34, '花育25号', ?)
                RETURNING id
                """, Long.class, sowDate);
    }
}
