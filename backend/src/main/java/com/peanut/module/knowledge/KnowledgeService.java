package com.peanut.module.knowledge;

import static com.peanut.module.knowledge.KnowledgeModels.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.Validator;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
class KnowledgeService {
    private static final List<String> CSV_COLUMNS = List.of("sourceTitle", "content", "category", "variety", "growthStage");
    private static final int MAX_BATCH_SIZE = 100;
    private final KnowledgeRepository records;
    private final KnowledgeModelClient model;
    private final ObjectMapper json;
    private final Validator validator;
    private final FieldQuestionContext context;

    KnowledgeService(KnowledgeRepository records, KnowledgeModelClient model, ObjectMapper json, Validator validator, FieldQuestionContext context) {
        this.records = records;
        this.model = model;
        this.json = json;
        this.validator = validator;
        this.context = context;
    }

    Page<Chunk> chunks(Pageable page, String keyword, String category, String variety, String growthStage) {
        return records.chunks(newest(page), keyword, category, variety, growthStage);
    }

    Chunk citation(long id) {
        return records.chunk(id).orElseThrow(KnowledgeService::chunkNotFound);
    }

    Chunk update(long id, JsonNode body) {
        model.update(id, readChunk(body));
        return citation(id);
    }

    void delete(long id) {
        if (!records.delete(id)) throw chunkNotFound();
    }

    void enabled(long id,boolean enabled) {
        if(!records.enabled(id,enabled)) throw chunkNotFound();
    }

    Chunk reembed(long id) {
        var chunk=citation(id);
        String vector=model.vectors(List.of(chunk.content())).getFirst();
        if(!records.setVector(chunk,vector)) throw new ResponseStatusException(HttpStatus.CONFLICT,"片段已更新，请刷新后重试");
        return citation(id);
    }

    static ResponseStatusException chunkNotFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "知识片段不存在");
    }

    Object insert(JsonNode body) {
        if (!body.isArray()) {
            return Map.of("chunkId", model.embed(readChunk(body)));
        }
        if (body.isEmpty() || body.size() > MAX_BATCH_SIZE) {
            throw badRequest("批量录入需要 1 至 100 条知识片段");
        }
        List<Long> ids = new ArrayList<>();
        List<ImportFailure> failures = new ArrayList<>();
        int row = 0;
        for (JsonNode item : body) {
            row++;
            try {
                ids.add(model.embed(readChunk(item)));
            } catch (ResponseStatusException error) {
                failures.add(new ImportFailure(row, error.getReason()));
            }
        }
        return new ImportResult(ids.size(), failures.size(), ids, failures);
    }

    ImportResult csv(MultipartFile file) {
        return csv(file, null);
    }

    ImportResult csv(MultipartFile file, String documentTitle) {
        try {
            String sourceFile = baseName(file.getOriginalFilename());
            String title = resolveCsvDocumentTitle(documentTitle, sourceFile);
            return csv(file.getInputStream(), MAX_BATCH_SIZE, title, sourceFile);
        } catch (IOException error) {
            throw badRequest("CSV 文件无法读取");
        }
    }

    long importChunk(ChunkRequest request) {
        validate(request);
        return model.embed(request);
    }

    ImportResult csv(InputStream input, int limit) {
        return csv(input, limit, null, null);
    }

    ImportResult csv(InputStream input, int limit, String documentTitle, String sourceFile) {
        List<NumberedChunk> chunks = readCsv(input, limit, documentTitle, sourceFile);
        List<Long> ids = new ArrayList<>();
        List<ImportFailure> failures = new ArrayList<>();
        for (NumberedChunk chunk : chunks) {
            try {
                ids.add(importChunk(chunk.request()));
            } catch (ResponseStatusException error) {
                failures.add(new ImportFailure(chunk.number(), error.getReason()));
            }
        }
        return new ImportResult(ids.size(), failures.size(), ids, failures);
    }

    Answer answer(Question request, Long userId) {
        var question = normalized(request);
        return save(question,model.answer(question, profile(question)),userId);
    }

    Answer stream(Question request, Long userId, java.util.function.BiConsumer<String,JsonNode> events) {
        var question = normalized(request);
        var reply = model.stream(question,profile(question),events);
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        return save(question,reply,userId);
    }

    private Map<String,Object> profile(Question question) {
        return question.fieldId()==null ? null : context.load(question.fieldId());
    }

    private Question normalized(Question request) {
        if (request.fieldId() != null && !records.fieldExists(request.fieldId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "所选地块不存在");
        }
        return new Question(request.question().strip(), request.fieldId(), request.history(),request.sessionId());
    }

    private Answer save(Question question, ModelAnswer reply, Long userId) {
        Set<Long> distinctIds = new java.util.LinkedHashSet<>(reply.sources());
        return records.saveAnswer(question,reply,List.copyOf(distinctIds),userId)
                .withSources(records.titles(distinctIds),reply.provider(),reply.model());
    }

    void deleteHistory(long id, List<Long> fields, Long userId) {
        if (!records.deleteHistory(id, fields,userId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"问答记录不存在或不在当前地块范围内");
        }
    }

    Page<Chunk> citedDocument(long id, Pageable page) {
        return records.chunks(newest(page),"","","","",id);
    }

    Page<Answer> history(Long fieldId, String keyword, Pageable page, Long userId, List<Long> fields,
                         java.util.UUID session, boolean grouped, boolean unlinked) {
        if (fieldId != null && fieldId <= 0) {
            throw badRequest("地块编号必须为正数");
        }
        Page<LoggedAnswer> result = records.history(fieldId,keyword,newest(page),userId,fields,session,grouped,unlinked);
        Set<Long> ids = new HashSet<>();
        result.forEach(entry -> ids.addAll(entry.sourceIds()));
        Map<Long, Source> titles = records.titles(ids);
        return result.map(entry -> entry.withSources(titles));
    }

    private List<NumberedChunk> readCsv(InputStream input, int limit, String documentTitle, String sourceFile) {
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, decoder))) {
            reader.mark(1);
            if (reader.read() != '\ufeff') {
                reader.reset();
            }
            CSVFormat format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build();
            try (CSVParser parser = format.parse(reader)) {
                if (!CSV_COLUMNS.equals(parser.getHeaderNames())) {
                    throw badRequest("CSV 表头应为 sourceTitle,content,category,variety,growthStage");
                }
                List<NumberedChunk> rows = new ArrayList<>();
                for (CSVRecord row : parser) {
                    if (rows.size() == limit) {
                        throw badRequest("本次剩余可导入 " + limit + " 条知识片段，请拆分 CSV");
                    }
                    ObjectNode metadata = json.createObjectNode();
                    if (documentTitle != null && !documentTitle.isBlank()) {
                        metadata.put("documentTitle", documentTitle);
                        metadata.put("format", "csv");
                    }
                    if (sourceFile != null && !sourceFile.isBlank()) {
                        metadata.put("sourceFile", sourceFile);
                    }
                    for (String name : CSV_COLUMNS.subList(2, CSV_COLUMNS.size())) {
                        if (row.isSet(name) && !row.get(name).isBlank()) {
                            metadata.put(name, row.get(name).strip());
                        }
                    }
                    rows.add(new NumberedChunk(row.getRecordNumber() + 1,
                            new ChunkRequest(row.isSet("sourceTitle") ? row.get("sourceTitle") : null,
                                    row.isSet("content") ? row.get("content") : null, metadata)));
                }
                return rows;
            }
        } catch (IOException | UncheckedIOException | IllegalArgumentException error) {
            throw badRequest("CSV 无法解析，请检查 UTF-8 编码和引号格式");
        }
    }

    private static String baseName(String filename) {
        if (filename == null || filename.isBlank()) {
            return null;
        }
        String normalized = filename.replace('\\', '/').strip();
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return name.isBlank() ? null : name;
    }

    private static String resolveCsvDocumentTitle(String explicitTitle, String sourceFile) {
        String candidate = explicitTitle != null && !explicitTitle.isBlank() ? explicitTitle.strip() : sourceFile;
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        if (candidate.toLowerCase(java.util.Locale.ROOT).endsWith(".csv")) {
            candidate = candidate.substring(0, candidate.length() - 4).strip();
        }
        if (candidate.isBlank()) {
            return null;
        }
        return candidate.length() > 200 ? candidate.substring(0, 200) : candidate;
    }

    private ChunkRequest readChunk(JsonNode body) {
        if (!body.isObject()) {
            throw badRequest("每条知识片段必须是 JSON 对象");
        }
        try {
            ChunkRequest request = json.treeToValue(body, ChunkRequest.class);
            validate(request);
            return request;
        } catch (JsonProcessingException error) {
            throw badRequest("知识片段的格式有误");
        }
    }

    private void validate(ChunkRequest chunk) {
        String errors = validator.validate(chunk).stream()
                .map(error -> error.getPropertyPath() + " " + error.getMessage())
                .sorted().collect(Collectors.joining(", "));
        if (!errors.isEmpty()) {
            throw badRequest(errors);
        }
        if (chunk.metadata() != null && !chunk.metadata().isObject()) {
            throw badRequest("metadata 必须是 JSON 对象");
        }
    }

    private Pageable newest(Pageable page) {
        return PageRequest.of(page.getPageNumber(), Math.min(page.getPageSize(), 100),
                Sort.by(Sort.Direction.DESC, "createdAt", "id"));
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private record NumberedChunk(long number, ChunkRequest request) {
    }
}
