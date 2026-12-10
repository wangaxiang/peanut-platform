package com.peanut.module.knowledge;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

final class KnowledgeModels {
    private KnowledgeModels() {
    }

    record ChunkRequest(@NotBlank @Size(max = 200) String sourceTitle,
                        @NotBlank @Size(max = 5000) String content, JsonNode metadata) {
    }

    record Chunk(long id, String sourceTitle, String content, JsonNode metadata, OffsetDateTime createdAt, Long documentId, boolean enabled) {
        Chunk(long id, String sourceTitle, String content, JsonNode metadata, OffsetDateTime createdAt) {
            this(id,sourceTitle,content,metadata,createdAt,null,true);
        }
    }

    record ImportResult(int successCount, int failureCount, List<Long> chunkIds, List<ImportFailure> failures) {
    }

    record ImportFailure(long row, String message) {
    }

    record PriorTurn(@NotBlank @Size(max = 2000) String question, @NotBlank @Size(max = 8000) String answer) {
    }

    record Question(@NotBlank @Size(max = 2000) String question, @Positive Long fieldId,
                    @Size(max = 3) List<@NotNull @Valid PriorTurn> history, UUID sessionId) {
        Question(String question, Long fieldId, List<PriorTurn> history) { this(question,fieldId,history,null); }
    }

    record Source(long chunkId, String sourceTitle, String sectionTitle, Long documentId) {
    }

    record Answer(long id, String question, String answer, Long fieldId, List<Source> sources,
                  OffsetDateTime createdAt, boolean truncated, boolean grounded, UUID sessionId) {
    }

    record LoggedAnswer(long id, String question, String answer, Long fieldId, List<Long> sourceIds,
                        OffsetDateTime createdAt, UUID sessionId, boolean truncated, Boolean grounded) {
        Answer withSources(Map<Long, Source> titles) {
            return new Answer(id, question, answer, fieldId,
                    sourceIds.stream().map(chunkId -> titles.getOrDefault(chunkId,new Source(chunkId,
                            "资料 #" + chunkId,null,null))).toList(), createdAt, truncated,
                    grounded==null?!sourceIds.isEmpty():grounded, sessionId);
        }
    }

    record EmbedResponse(@JsonProperty("chunk_id") Long chunkId) {
    }

    record ModelAnswer(String answer, List<Long> sources, boolean truncated, Boolean grounded) {
        ModelAnswer(String answer,List<Long> sources,boolean truncated) {this(answer,sources,truncated,null);}
    }
}
