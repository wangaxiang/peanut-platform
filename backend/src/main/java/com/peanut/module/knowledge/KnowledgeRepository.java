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
import java.util.UUID;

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
    private static final String ANSWER_COLUMNS="id, question, answer, field_id, sources, created_at, session_id, grounded, truncated";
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
                SELECT id, source_title, content, metadata, created_at, document_id, enabled FROM knowledge_chunk
                """ + condition + """
                ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset
                """, parameters, this::mapChunk);
        long count = jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk" + condition, parameters, Long.class);
        return new PageImpl<>(chunks, page, count);
    }

    java.util.Optional<Chunk> chunk(long id) {
        return jdbc.query("SELECT id, source_title, content, metadata, created_at, document_id, enabled FROM knowledge_chunk WHERE id=:id",
                Map.of("id", id), this::mapChunk).stream().findFirst();
    }

    @org.springframework.transaction.annotation.Transactional
    boolean delete(long id) {
        jdbc.getJdbcTemplate().execute("SELECT pg_advisory_xact_lock(67412036)");
        var docs=jdbc.query("DELETE FROM knowledge_chunk WHERE id=:id RETURNING document_id",Map.of("id",id),
                (row,index)->row.getObject(1,Long.class));
        if(docs.isEmpty()) return false;
        if(docs.getFirst()!=null) jdbc.update("""
                DELETE FROM knowledge_document d WHERE d.id=:id
                  AND NOT EXISTS(SELECT 1 FROM knowledge_chunk c WHERE c.document_id=d.id)
                """,Map.of("id",docs.getFirst()));
        return true;
    }

    boolean enabled(long id,boolean enabled) {
        return jdbc.update("UPDATE knowledge_chunk SET enabled=:enabled WHERE id=:id",Map.of("id",id,"enabled",enabled))==1;
    }

    boolean setVector(Chunk expected,String vector) {
        return jdbc.update("""
                UPDATE knowledge_chunk SET embedding=CAST(:vector AS vector) WHERE id=:id AND content=:content
                """,Map.of("id",expected.id(),"content",expected.content(),"vector",vector))==1;
    }

    private Chunk mapChunk(ResultSet row, int index) throws SQLException {
        return new Chunk(row.getLong("id"), row.getString("source_title"), row.getString("content"),
                readMetadata(row.getString("metadata")), row.getObject("created_at", OffsetDateTime.class),
                row.getObject("document_id", Long.class),row.getBoolean("enabled"));
    }

    private static String pattern(String value) {
        return "%" + value.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    boolean fieldExists(long fieldId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM field WHERE id = :id)",
                Map.of("id", fieldId), Boolean.class));
    }

    LoggedAnswer saveAnswer(Question request, ModelAnswer reply, List<Long> sources, Long userId) {
        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("fieldId", request.fieldId(), Types.BIGINT).addValue("question", request.question())
                .addValue("answer", reply.answer()).addValue("sources", sources.toString())
                .addValue("session",request.sessionId()==null?UUID.randomUUID():request.sessionId())
                .addValue("user",userId,Types.BIGINT).addValue("truncated",reply.truncated())
                .addValue("grounded",reply.grounded()==null?!sources.isEmpty():reply.grounded());
        return jdbc.queryForObject("""
                INSERT INTO qa_log (question, answer, field_id, sources, session_id, user_id, grounded, truncated)
                VALUES (:question, :answer, :fieldId, CAST(:sources AS jsonb), :session, :user, :grounded, :truncated)
                RETURNING
                """+ANSWER_COLUMNS, parameters, this::mapAnswer);
    }

    boolean deleteHistory(long id, List<Long> fields, Long user) {
        var params = new MapSqlParameterSource("id",id).addValue("user",user,Types.BIGINT);
        String visible = visibleFields(fields,params).replace("field_id","q.field_id");
        return jdbc.update("""
                DELETE FROM qa_log q USING qa_log selected
                WHERE selected.id=:id AND selected.user_id IS NOT DISTINCT FROM :user
                  AND q.user_id IS NOT DISTINCT FROM :user AND q.session_id=selected.session_id
                  AND q.field_id IS NOT DISTINCT FROM selected.field_id
                """ + visible,
                params)>0;
    }

    Page<LoggedAnswer> history(Long fieldId, String keyword, Pageable page, Long user, List<Long> fields,
                               UUID session, boolean grouped, boolean unlinked) {
        String condition = " WHERE (question ILIKE :keyword ESCAPE '!' OR answer ILIKE :keyword ESCAPE '!')"
                + " AND user_id IS NOT DISTINCT FROM :user"
                + (fieldId == null ? unlinked?" AND field_id IS NULL":"" : " AND field_id = :fieldId ")
                + (session == null ? "" : " AND session_id = :session ");
        MapSqlParameterSource parameters = new MapSqlParameterSource("fieldId", fieldId).addValue("keyword",pattern(keyword))
                .addValue("limit", page.getPageSize()).addValue("offset", page.getOffset())
                .addValue("user",user,Types.BIGINT).addValue("session",session);
        condition += visibleFields(fields,parameters);
        String selection = grouped ? "SELECT DISTINCT ON (session_id,field_id) "+ANSWER_COLUMNS+" FROM qa_log"+condition+
                " ORDER BY session_id,field_id,created_at DESC,id DESC" : "SELECT "+ANSWER_COLUMNS+" FROM qa_log"+condition;
        List<LoggedAnswer> answers = jdbc.query("SELECT * FROM ("+selection+
                ") visible ORDER BY created_at DESC,id DESC LIMIT :limit OFFSET :offset", parameters, this::mapAnswer);
        long count = jdbc.queryForObject("SELECT count(*) FROM ("+selection+") visible",parameters,Long.class);
        return new PageImpl<>(answers, page, count);
    }

    private static String visibleFields(List<Long> fields, MapSqlParameterSource params) {
        if(fields==null) return "";
        if(fields.isEmpty()) return " AND field_id IS NULL";
        params.addValue("fields",fields);
        return " AND (field_id IS NULL OR field_id IN (:fields))";
    }

    Map<Long, Source> titles(Set<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return jdbc.query("""
                SELECT c.id,coalesce(d.title,c.source_title) AS title,c.document_id,
                       coalesce(c.metadata->>'chapter',c.metadata->>'section',c.metadata->>'sectionTitle') AS section
                FROM knowledge_chunk c LEFT JOIN knowledge_document d ON c.document_id=d.id WHERE c.id IN (:ids)
                """, Map.of("ids", ids),
                result -> {
                    Map<Long, Source> titles = new HashMap<>();
                    while (result.next()) {
                        long id = result.getLong("id");
                        String title = result.getString("title");
                        titles.put(id,new Source(id,title == null || title.isBlank() ? "资料 #" + id : title,
                                result.getString("section"),result.getObject("document_id",Long.class)));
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
                row.getObject("field_id", Long.class), sourceIds, row.getObject("created_at", OffsetDateTime.class),
                row.getObject("session_id",UUID.class),row.getBoolean("truncated"),row.getObject("grounded",Boolean.class));
    }

    private JsonNode readMetadata(String value) throws SQLException {
        try {
            return value == null ? json.createObjectNode() : json.readTree(value);
        } catch (IOException error) {
            throw new SQLException("Invalid stored knowledge metadata", error);
        }
    }
}
