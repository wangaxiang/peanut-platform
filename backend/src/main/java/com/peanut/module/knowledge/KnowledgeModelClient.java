package com.peanut.module.knowledge;

import static com.peanut.module.knowledge.KnowledgeModels.*;

import java.net.http.HttpClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import java.time.Duration;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Component
public class KnowledgeModelClient {
    private final RestClient client;
    private final RestClient reactClient;
    private final RestClient briefClient;
    private final ObjectMapper json;
    private final RestClient documentClient;

    KnowledgeModelClient(@Value("${ai-service.base-url}") String url, ObjectMapper json) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(570));
        this.client = RestClient.builder().baseUrl(url).requestFactory(factory).build();
        var reactFactory = new JdkClientHttpRequestFactory(http);
        reactFactory.setReadTimeout(Duration.ofSeconds(30));
        this.reactClient = RestClient.builder().baseUrl(url).requestFactory(reactFactory).build();
        var briefFactory = new JdkClientHttpRequestFactory(http);
        briefFactory.setReadTimeout(Duration.ofSeconds(10));
        this.briefClient = RestClient.builder().baseUrl(url).requestFactory(briefFactory).build();
        this.json = json;
        var documentFactory = new JdkClientHttpRequestFactory(http);
        documentFactory.setReadTimeout(Duration.ofMinutes(40));
        this.documentClient = RestClient.builder().baseUrl(url).requestFactory(documentFactory).build();
    }

    long embed(ChunkRequest chunk) {
        EmbedResponse response = post("/embed", chunkBody(chunk), EmbedResponse.class);
        if (response == null || response.chunkId() == null || response.chunkId() <= 0) {
            throw unavailable("向量服务没有返回片段编号");
        }
        return response.chunkId();
    }

    void update(long id, ChunkRequest chunk) {
        try {
            EmbedResponse response = client.put().uri("/embed/{id}", id).body(chunkBody(chunk))
                    .retrieve().body(EmbedResponse.class);
            if (response == null || !Long.valueOf(id).equals(response.chunkId())) {
                throw unavailable("向量服务没有返回正确的片段编号");
            }
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound error) {
            throw KnowledgeService.chunkNotFound();
        } catch (RestClientException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "本地知识模型暂不可用，请稍后重试", error);
        }
    }

    List<String> vectors(List<String> contents) {
        var result = post("/embed/batch", contents, BatchVectors.class);
        if (result == null || result.vectors() == null || result.vectors().size() != contents.size()) {
            throw unavailable("向量服务返回的批次大小不一致");
        }
        return result.vectors();
    }

    public SearchHits search(String question, String variety, String stage) {
        return retrieve(question,variety,stage);
    }

    public SearchHits retrieve(String question, String variety, String stage) {
        return post("/retrieve", Map.of("question", question, "variety", variety, "growth_stage", stage),
                SearchHits.class);
    }

    void extract(Path source, Path destination, String format) throws IOException {
        transfer(documentClient.post().uri("/documents/extract?file_format={format}", format)
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(new FileSystemResource(source)), destination);
    }

    void fetch(String url, Path destination) throws IOException {
        transfer(client.post().uri("/documents/web").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("url", url)), destination);
    }

    private void transfer(RestClient.RequestBodySpec request, Path destination) throws IOException {
        try {
            request.exchange((sent, response) -> {
                if (!response.getStatusCode().is2xxSuccessful()) {
                    var type=response.getHeaders().getContentType();
                    var body=type!=null&&type.isCompatibleWith(MediaType.APPLICATION_JSON)?json.readTree(response.getBody()):null;
                    String detail=body==null?"无法提取资料":body.path("detail").asText("无法提取资料");
                    throw new IllegalArgumentException(detail);
                }
                Files.copy(response.getBody(), destination, StandardCopyOption.REPLACE_EXISTING);
                return null;
            });
        } catch (RestClientException error) {
            if (error.getCause() instanceof IOException io) throw io;
            throw new IOException("本地文档解析服务暂不可用", error);
        }
    }

    record BatchVectors(List<String> vectors) {}
    public record Hit(long id, String sourceTitle, String content, double score, Long documentId, boolean passedThreshold) {}
    public record SearchHits(List<Hit> hits, double threshold) {}

    private Map<String, Object> chunkBody(ChunkRequest chunk) {
        return Map.of("source_title", chunk.sourceTitle().strip(), "content", chunk.content().strip(),
                "metadata", chunk.metadata() == null ? json.createObjectNode() : chunk.metadata());
    }

    private ObjectNode questionBody(Question request, Map<String,Object> context) {
        ObjectNode body = json.createObjectNode().put("question", request.question());
        if (request.fieldId() != null) {
            body.put("field_id", request.fieldId());
        }
        if (request.history() != null && !request.history().isEmpty()) {
            body.set("history", json.valueToTree(request.history()));
        }
        if (context != null) body.set("field_context", json.valueToTree(context));
        return body;
    }

    ModelAnswer stream(Question request, Map<String,Object> context,
                       java.util.function.BiConsumer<String, JsonNode> events) {
        var done = streamEvents("/qa/stream",questionBody(request,context),(name,data) -> {
            if (name.equals("delta") || name.equals("stage") && !"profile".equals(data.path("phase").asText())) events.accept(name,data);
        });
        return valid(json.convertValue(done, ModelAnswer.class));
    }

    public JsonNode reactStep(Map<String,Object> body) {
        try {
            var result=reactClient.post().uri("/agent/react-step").body(body).retrieve().body(JsonNode.class);
            if (result!=null && result.hasNonNull("type")) return result;
        } catch (RestClientException unavailable) {
            // Let the orchestrator supply local evidence and stream the fallback.
        }
        return json.createObjectNode().put("type","fallback_local");
    }

    public JsonNode reactStream(Map<String,Object> body, java.util.function.BiConsumer<String,JsonNode> events) {
        return streamEvents("/agent/react-stream",body,events);
    }

    public JsonNode morningBrief(String fieldName, Map<String,Object> summary) {
        try {
            return briefClient.post().uri("/agent/morning-brief")
                    .body(Map.of("field_name",fieldName,"summary",summary)).retrieve().body(JsonNode.class);
        } catch (RestClientException unavailable) {
            return null;
        }
    }

    public JsonNode agentStatus() {
        try {
            var status=client.get().uri("/agent/llm-status").retrieve().body(JsonNode.class);
            if (status==null || !status.isObject()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"模型服务返回了无效状态");
            }
            return status;
        } catch (RestClientException error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"无法读取模型服务状态",error);
        }
    }

    public JsonNode parseWatchdog(Object request) {
        return post("/agent/parse-watchdog",request,JsonNode.class);
    }

    public JsonNode parseAgentEvents(Object request) {
        return post("/agent/parse-events",request,JsonNode.class);
    }

    private JsonNode streamEvents(String path,Object body,java.util.function.BiConsumer<String,JsonNode> events) {
        return client.post().uri(path).accept(MediaType.TEXT_EVENT_STREAM)
                .body(body).exchange((out,response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) throw unavailable("本地问答服务暂不可用");
                    try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(response.getBody(),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                        String name = "", line;
                        var payload = new StringBuilder();
                        while (!Thread.currentThread().isInterrupted() && (line = reader.readLine()) != null) {
                            if (!line.isEmpty()) {
                                if (line.startsWith("event:")) name=line.substring(6).strip();
                                if (line.startsWith("data:")) {
                                    if (!payload.isEmpty()) payload.append('\n');
                                    payload.append(line.substring(line.startsWith("data: ")?6:5));
                                }
                                continue;
                            }
                            if (payload.isEmpty() || !List.of("stage","meta","delta","done","error").contains(name)) {
                                name="";
                                payload.setLength(0);
                                continue;
                            }
                            JsonNode data = json.readTree(payload.toString());
                            switch (name) {
                                case "stage","meta","delta" -> events.accept(name,data);
                                case "done" -> { return data; }
                                case "error" -> throw unavailable(data.path("message").asText("本地问答服务暂不可用"));
                                default -> { }
                            }
                            name="";
                            payload.setLength(0);
                        }
                    }
                    throw unavailable("问答流提前结束");
                });
    }

    ModelAnswer answer(Question request, Map<String,Object> context) {
        return valid(post("/qa", questionBody(request,context), ModelAnswer.class));
    }

    private ModelAnswer valid(ModelAnswer response) {
        if (response == null || response.answer() == null || response.answer().isBlank() || response.sources() == null) {
            throw unavailable("问答服务没有返回有效内容");
        }
        return response;
    }

    private <T> T post(String path, Object body, Class<T> responseType) {
        try {
            return client.post().uri(path).body(body).retrieve().body(responseType);
        } catch (RestClientException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "本地知识模型暂不可用，请稍后重试", error);
        }
    }

    private ResponseStatusException unavailable(String text) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, text);
    }
}
