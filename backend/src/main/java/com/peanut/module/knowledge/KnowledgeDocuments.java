package com.peanut.module.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

import static com.peanut.module.knowledge.KnowledgeTextChunks.*;

@Service
class KnowledgeDocuments {
    private static final int BATCH = 24;
    private final NamedParameterJdbcTemplate jdbc;
    private final KnowledgeRepository chunks;
    private final KnowledgeModelClient model;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    KnowledgeDocuments(NamedParameterJdbcTemplate jdbc, KnowledgeRepository chunks, KnowledgeModelClient model,
                       ObjectMapper json, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.chunks = chunks;
        this.model = model;
        this.json = json;
        this.transaction = transaction;
    }

    record Document(long id, String title, String format, long chunkCount, String category, String growthStage,
                    OffsetDateTime createdAt,boolean enabled) {}
    record WriteResult(int imported, int skipped) {}
    private record VectorBlock(Block block,String vector) {}

    Page<Document> list(Pageable page, String keyword) {
        return list(page,keyword,"","");
    }

    Page<Document> list(Pageable page, String keyword,String category,String format) {
        var params = Map.of("limit",page.getPageSize(),"offset",page.getOffset(),"keyword",keyword,
                "category",category,"format",format);
        String filtered = """
                WITH grouped AS (
                SELECT d.id, d.title, d.format, d.created_at,d.enabled, count(c.id) AS chunks,
                       mode() WITHIN GROUP(ORDER BY nullif(c.metadata->>'category', '')) AS category,
                       mode() WITHIN GROUP(ORDER BY nullif(c.metadata->>'growthStage', '')) AS stage
                FROM knowledge_document d JOIN knowledge_chunk c ON c.document_id=d.id
                WHERE (strpos(lower(d.title), lower(:keyword)) > 0 OR :keyword = '')
                  AND (:format='' OR d.format=:format)
                GROUP BY d.id
                )
                """;
        var result = jdbc.query(filtered+"""
                SELECT * FROM grouped WHERE (:category='' OR category=:category)
                ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset
                """, params, (row, index) -> new Document(row.getLong("id"), row.getString("title"), row.getString("format"),
                row.getLong("chunks"), row.getString("category"), row.getString("stage"),
                row.getObject("created_at", OffsetDateTime.class),row.getBoolean("enabled")));
        long count = jdbc.queryForObject(filtered+
                "SELECT count(*) FROM grouped WHERE (:category='' OR category=:category)",params,Long.class);
        return new PageImpl<>(result, page, count);
    }

    Page<KnowledgeModels.Chunk> chunks(long id, Pageable page,String keyword,String category,String variety,String stage) {
        return chunks.chunks(page,keyword,category,variety,stage,id);
    }

    void enabled(long id,boolean enabled) {
        if(jdbc.update("UPDATE knowledge_document SET enabled=:enabled WHERE id=:id",Map.of("id",id,"enabled",enabled))==0)
            throw missing();
    }

    void rename(long id, String title) {
        transaction.executeWithoutResult(status -> {
            lock();
            var params = Map.of("id", id, "title", title.strip());
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM knowledge_document WHERE title_key=lower(:title) AND id<>:id)
                    """, params, Boolean.class))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "已有同名文档");
            }
            if (jdbc.update("UPDATE knowledge_document SET title=:title WHERE id=:id", params) == 0) throw missing();
            jdbc.update("""
                    UPDATE knowledge_chunk SET source_title=:title,
                        metadata=coalesce(metadata, '{}'::jsonb) || jsonb_build_object('documentTitle', CAST(:title AS text)),
                        content=CASE WHEN content LIKE '【资料：%' THEN
                            '【资料：' || translate(:title,'】','〕') || '｜章节：' ||
                            translate(coalesce(metadata->>'section','正文'),'】','〕') || '】' || chr(10) ||
                            regexp_replace(content, '^【资料：[^】]*】[[:space:]]*', '') ELSE content END
                    WHERE document_id=:id
                    """, params);
        });
    }

    void delete(long id) {
        transaction.executeWithoutResult(status -> {
            lock();
            if (jdbc.update("DELETE FROM knowledge_document WHERE id=:id", Map.of("id", id)) == 0) throw missing();
        });
    }

    int deleteBatch(List<Long> ids) {
        List<Long> selection=ids.stream().distinct().sorted().toList();
        return transaction.execute(status -> {
            lock();
            int deleted=jdbc.update("DELETE FROM knowledge_document WHERE id IN (:ids)",Map.of("ids",selection));
            if (deleted!=selection.size()) throw missing();
            return deleted;
        });
    }

    WriteResult store(Path plan, String fileName, String format, Parsed parsed, boolean overwrite,
                      IntConsumer progress) {
        try {
            Path prepared=Files.createTempFile(plan.getParent(),"vectors-",".jsonl");
            try {
                int duplicates=prepareVectors(plan,prepared,overwrite,progress);
                return write(prepared,fileName,format,parsed,overwrite,duplicates);
            } finally {
                Files.deleteIfExists(prepared);
            }
        } catch(IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private int prepareVectors(Path plan,Path prepared,boolean overwrite,IntConsumer progress) throws IOException {
        int processed=0,skipped=0;
        var seen=new HashSet<String>();
        try(var input=Files.newBufferedReader(plan);var output=Files.newBufferedWriter(prepared)) {
            while(true) {
                var batch=new ArrayList<Block>(BATCH);
                for(String line;batch.size()<BATCH&&(line=input.readLine())!=null;) batch.add(json.readValue(line,Block.class));
                if(batch.isEmpty()) break;
                int size=batch.size();
                if(!overwrite) {
                    seen.addAll(existingHashes(batch.stream().map(Block::body).toList()));
                    batch.removeIf(block->!seen.add(hash(block.body())));
                }
                if(!batch.isEmpty()) {
                    var vectors=model.vectors(batch.stream().map(Block::body).toList());
                    for(int index=0;index<batch.size();index++) {
                        output.write(json.writeValueAsString(new VectorBlock(batch.get(index),vectors.get(index))));
                        output.newLine();
                    }
                }
                skipped+=size-batch.size();
                processed+=size;
                progress.accept(processed);
            }
        }
        return skipped;
    }

    private List<String> existingHashes(List<String> texts) {
        return jdbc.queryForList("""
                SELECT encode(content_hash,'hex') FROM knowledge_chunk
                WHERE content_hash IN (SELECT decode(h,'hex') FROM unnest(ARRAY[:hashes]) h)
                """,Map.of("hashes",texts.stream().map(KnowledgeDocuments::hash).distinct().toList()),String.class);
    }

    private WriteResult write(Path plan,String fileName,String format,Parsed parsed,boolean overwrite,int duplicates) {
        return transaction.execute(status -> {
            lock();
            String title = parsed.title();
            var identity = Map.of("title", title, "format", format);
            Long id = jdbc.query("SELECT id FROM knowledge_document WHERE title_key=lower(btrim(:title)) FOR UPDATE",
                    identity, (row, index) -> row.getLong(1)).stream().findFirst().orElse(null);
            if (overwrite && id != null) {
                jdbc.update("DELETE FROM knowledge_chunk WHERE document_id=:id", Map.of("id", id));
                jdbc.update("UPDATE knowledge_document SET format=:format, created_at=now() WHERE id=:id",
                        Map.of("id", id, "format", format));
            }

            int written = 0;
            int skipped = duplicates;
            var present = new HashSet<String>();
            try (var input = Files.newBufferedReader(plan)) {
                while (true) {
                    var batch = new ArrayList<VectorBlock>(BATCH);
                    for (String line; batch.size() < BATCH && (line = input.readLine()) != null;) {
                        batch.add(json.readValue(line, VectorBlock.class));
                    }
                    if (batch.isEmpty()) break;
                    int size = batch.size();
                    if (!overwrite) {
                        present.addAll(existingHashes(batch.stream().map(row->row.block().body()).toList()));
                        batch.removeIf(row -> !present.add(hash(row.block().body())));
                    }
                    skipped += size - batch.size();
                    if (!batch.isEmpty()) {
                        if (id == null) {
                            id = jdbc.queryForObject("""
                                    INSERT INTO knowledge_document(title, format) VALUES (:title, :format)
                                    ON CONFLICT (title_key) DO UPDATE SET title=knowledge_document.title RETURNING id
                                    """, identity, Long.class);
                        }
                        writeBatch(id, title, fileName, format, parsed.tags(), batch);
                        written += batch.size();
                    }
                }
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
            return new WriteResult(written, skipped);
        });
    }

    private void writeBatch(long id, String title, String file, String format, Tags tags, List<VectorBlock> batch) {
        var params = new MapSqlParameterSource[batch.size()];
        for (int index = 0; index < batch.size(); index++) {
            var row = batch.get(index);
            var block = row.block();
            var metadata = json.createObjectNode().put("documentTitle", title).put("sourceFile", file)
                    .put("format", format).put("section", block.section());
            int archiveSeparator = file.indexOf(" / ");
            if (archiveSeparator >= 0) {
                metadata.put("archive", file.substring(0, archiveSeparator)).put("archiveEntry", file.substring(archiveSeparator + 3));
            }
            if (!tags.category().isBlank()) metadata.put("category", tags.category());
            if (!tags.variety().isBlank()) metadata.put("variety", tags.variety());
            if (!tags.growthStage().isBlank()) metadata.put("growthStage", tags.growthStage());
            String header = "【资料：" + title.replace('】', '〕') + "｜章节：" + block.section().replace('】', '〕') + "】\n";
            params[index] = new MapSqlParameterSource("id", id).addValue("title", title)
                    .addValue("content", header + block.body()).addValue("metadata", metadata.toString())
                    .addValue("vector", row.vector());
        }
        jdbc.batchUpdate("""
                INSERT INTO knowledge_chunk(document_id, source_title, content, metadata, embedding)
                VALUES (:id, :title, :content, CAST(:metadata AS jsonb), CAST(:vector AS vector))
                """, params);
    }

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private void lock() {
        jdbc.getJdbcTemplate().execute("SELECT pg_advisory_xact_lock(67412036)");
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "知识文档不存在");
    }

    static Pageable page(Pageable page) {
        return PageRequest.of(page.getPageNumber(), Math.min(100, page.getPageSize()));
    }
}
