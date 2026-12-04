package com.peanut.module.knowledge;

import static com.peanut.module.knowledge.KnowledgeModels.*;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class KnowledgeRepository {
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    KnowledgeRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Page<Chunk> chunks(Pageable page, String keyword, String category, String variety, String growthStage) {
        return chunks(page, keyword, category, variety, growthStage, null);
    }

    Page<Chunk> chunks(Pageable page, String keyword, String category, String variety, String growthStage, Long documentId) {
        String condition = """
                 WHERE (coalesce(source_title, '') ILIKE :keyword ESCAPE '!' OR content ILIKE :keyword ESCAPE '!')
                   AND coalesce(metadata->>'category', '') ILIKE :category ESCAPE '!'
                   AND coalesce(metadata->>'variety', '') ILIKE :variety ESCAPE '!'
                   AND coalesce(metadata->>'growthStage', '') ILIKE :stage ESCAPE '!'
                """ + (documentId == null ? "" : " AND document_id=:documentId ");
        var parameters = new MapSqlParameterSource("limit", page.getPageSize()).addValue("offset", page.getOffset())
                .addValue("keyword", pattern(keyword)).addValue("category", pattern(category))
                .addValue("variety", pattern(variety)).addValue("stage", pattern(growthStage));
        if (documentId != null) parameters.addValue("documentId", documentId);
        List<Chunk> chunks = jdbc.query("""
                SELECT id, source_title, content, metadata, created_at, document_id FROM knowledge_chunk
                """ + condition + """
                ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset
                """, parameters, this::mapChunk);
        long count = jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk" + condition, parameters, Long.class);
        return new PageImpl<>(chunks, page, count);
    }

    java.util.Optional<Chunk> chunk(long id) {
        return jdbc.query("SELECT id, source_title, content, metadata, created_at, document_id FROM knowledge_chunk WHERE id=:id",
                Map.of("id", id), this::mapChunk).stream().findFirst();
    }

    boolean delete(long id) {
        return jdbc.update("DELETE FROM knowledge_chunk WHERE id=:id", Map.of("id", id)) == 1;
    }

    private Chunk mapChunk(ResultSet row, int index) throws SQLException {
        return new Chunk(row.getLong("id"), row.getString("source_title"), row.getString("content"),
                readMetadata(row.getString("metadata")), row.getObject("created_at", OffsetDateTime.class),
                row.getObject("document_id", Long.class));
    }

    private static String pattern(String value) {
        return "%" + value.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    boolean fieldExists(long fieldId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM field WHERE id = :id)",
                Map.of("id", fieldId), Boolean.class));
    }

    LoggedAnswer saveAnswer(Question request, String answer, List<Long> sources) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("fieldId", request.fieldId(), Types.BIGINT).addValue("question", request.question())
                .addValue("answer", answer).addValue("sources", sources.toString());
        return jdbc.queryForObject("""
                INSERT INTO qa_log (question, answer, field_id, sources)
                VALUES (:question, :answer, :fieldId, CAST(:sources AS jsonb))
                RETURNING id, question, answer, field_id, sources, created_at
                """, parameters, this::mapAnswer);
    }

    boolean deleteHistory(long id, List<Long> fields) {
        if (fields != null && fields.isEmpty()) return false;
        var parameters = new MapSqlParameterSource("id", id);
        if (fields != null) parameters.addValue("fields", fields);
        return jdbc.update("DELETE FROM qa_log WHERE id=:id" +
                (fields == null ? "" : " AND field_id IN (:fields)"),parameters) == 1;
    }

    Page<LoggedAnswer> history(Long fieldId, String keyword, Pageable page) {
        String condition = " WHERE (question ILIKE :keyword ESCAPE '!' OR answer ILIKE :keyword ESCAPE '!')"
                + (fieldId == null ? "" : " AND field_id = :fieldId ");
        MapSqlParameterSource parameters = new MapSqlParameterSource("fieldId", fieldId).addValue("keyword",pattern(keyword))
                .addValue("limit", page.getPageSize()).addValue("offset", page.getOffset());
        List<LoggedAnswer> answers = jdbc.query("""
                SELECT id, question, answer, field_id, sources, created_at FROM qa_log
                """ + condition + """
                ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset
                """, parameters, this::mapAnswer);
        long count = jdbc.queryForObject("SELECT count(*) FROM qa_log" + condition, parameters, Long.class);
        return new PageImpl<>(answers, page, count);
    }

    Map<Long, String> titles(Set<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return jdbc.query("SELECT id, source_title FROM knowledge_chunk WHERE id IN (:ids)", Map.of("ids", ids),
                result -> {
                    Map<Long, String> titles = new HashMap<>();
                    while (result.next()) {
                        long id = result.getLong("id");
                        String title = result.getString("source_title");
                        titles.put(id, title == null || title.isBlank() ? "资料 #" + id : title);
                    }
                    return titles;
                });
    }

    private LoggedAnswer mapAnswer(ResultSet row, int index) throws SQLException {
        String sourceJson = row.getString("sources");
        List<Long> sourceIds;
        try {
            sourceIds = sourceJson == null ? List.of() : json.readValue(sourceJson, new TypeReference<>() {});
        } catch (IOException error) {
            throw new SQLException("Invalid stored knowledge sources", error);
        }
        return new LoggedAnswer(row.getLong("id"), row.getString("question"), row.getString("answer"),
                row.getObject("field_id", Long.class), sourceIds, row.getObject("created_at", OffsetDateTime.class));
    }

    private JsonNode readMetadata(String value) throws SQLException {
        try {
            return value == null ? json.createObjectNode() : json.readTree(value);
        } catch (IOException error) {
            throw new SQLException("Invalid stored knowledge metadata", error);
        }
    }
}
