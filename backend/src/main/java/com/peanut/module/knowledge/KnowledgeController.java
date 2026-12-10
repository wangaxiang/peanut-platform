package com.peanut.module.knowledge;

import static com.peanut.module.knowledge.KnowledgeModels.*;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.peanut.common.ApiResult;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;
import com.peanut.module.auth.AuthHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/knowledge")
class KnowledgeController {
    private final KnowledgeService knowledge;
    private final KnowledgeFileImportService fileImport;

    private final String adminToken;
    private final ThreadPoolExecutor answers = new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8));
    private final java.util.concurrent.ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor();

    @PreDestroy
    void stopStreams() {
        answers.shutdownNow();
        heartbeats.shutdownNow();
    }

    KnowledgeController(KnowledgeService knowledge, KnowledgeFileImportService fileImport,
            @Value("${knowledge.admin-token:}") String adminToken) {
        this.adminToken = adminToken;
        this.knowledge = knowledge;
        this.fileImport = fileImport;
    }

    @GetMapping("/chunks")
    ApiResult<Page<Chunk>> chunks(Pageable page, HttpServletRequest request,
            @RequestParam(defaultValue = "") String keyword, @RequestParam(defaultValue = "") String category,
            @RequestParam(defaultValue = "") String variety, @RequestParam(defaultValue = "") String growthStage) {
        requireAdmin(request);
        return ApiResult.ok(knowledge.chunks(page, keyword, category, variety, growthStage));
    }

    @PostMapping("/chunks")
    ApiResult<Object> chunks(@RequestBody JsonNode body,
                            HttpServletRequest request) {
        requireAdmin(request);
        return ApiResult.ok(knowledge.insert(body));
    }

    @PostMapping(value = "/chunks/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResult<ImportResult> importCsv(@RequestParam MultipartFile file,
                                      @RequestParam(defaultValue = "") String documentTitle,
                                      HttpServletRequest request) {
        requireAdmin(request);
        return ApiResult.ok(knowledge.csv(file, documentTitle));
    }

    @PostMapping(value = "/chunks/import/file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResult<KnowledgeFileImportService.ImportSummary> importFile(@RequestParam MultipartFile file,
            HttpServletRequest request) {
        requireAdmin(request);
        return ApiResult.ok(fileImport.importFile(file));
    }

    @GetMapping("/citations/{id}")
    ApiResult<Chunk> citation(@PathVariable long id) {
        return ApiResult.ok(knowledge.citation(id));
    }

    @PutMapping("/chunks/{id}")
    ApiResult<Chunk> update(@PathVariable long id, @RequestBody JsonNode body, HttpServletRequest request) {
        requireAdmin(request);
        return ApiResult.ok(knowledge.update(id, body));
    }

    @DeleteMapping("/chunks/{id}")
    ApiResult<Void> delete(@PathVariable long id, HttpServletRequest request) {
        requireAdmin(request);
        knowledge.delete(id);
        return ApiResult.ok(null);
    }

    record Enabled(@jakarta.validation.constraints.NotNull Boolean enabled) {}

    @PutMapping("/chunks/{id}/enabled")
    ApiResult<Void> enabled(@PathVariable long id,@Valid @RequestBody Enabled input,HttpServletRequest request) {
        requireAdmin(request);
        knowledge.enabled(id,input.enabled());
        return ApiResult.ok(null);
    }

    @PostMapping("/chunks/{id}/reembed")
    ApiResult<Chunk> reembed(@PathVariable long id,HttpServletRequest request) {
        requireAdmin(request);
        return ApiResult.ok(knowledge.reembed(id));
    }

    void requireAdmin(HttpServletRequest request) {
        var user = AuthHttp.user(request);
        if (user != null) {
            if ("ADMIN".equals(user.role())) return;
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "需要知识库管理员权限");
        }
        if (!adminToken.isBlank() && !AuthHttp.matchesKnowledgeToken(adminToken,
                request.getHeader("X-Knowledge-Admin-Token"))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请输入知识库管理密钥");
        }
    }

    @PostMapping("/qa")
    ApiResult<Answer> answer(@Valid @RequestBody Question question, HttpServletRequest request) {
        var user = AuthHttp.user(request);
        if (user != null && question.fieldId() != null) user.checkField(question.fieldId());
        return ApiResult.ok(knowledge.answer(question,user==null?null:user.id()));
    }

    @PostMapping(path="/qa/stream", produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> stream(@Valid @RequestBody Question question, HttpServletRequest request) {
        var user = AuthHttp.user(request);
        if (user != null && question.fieldId() != null) user.checkField(question.fieldId());
        var emitter = new SseEmitter(600_000L);
        var live = new java.util.concurrent.atomic.AtomicBoolean(true);
        var task = new FutureTask<Void>(() -> {
            try {
                send(emitter,"stage",Map.of("phase","profile","message","正在读取地块实时画像"));
                var answer = knowledge.stream(question,user==null?null:user.id(),(event,data) -> {
                    if (!live.get()) throw new java.util.concurrent.CancellationException();
                    send(emitter,event,data);
                });
                if (live.get()) {
                    send(emitter,"sources",answer.sources());
                    send(emitter,"done",answer);
                    emitter.complete();
                }
            } catch (java.util.concurrent.CancellationException | java.io.UncheckedIOException disconnected) {
                emitter.complete();
            } catch (RuntimeException failure) {
                try {
                    if (live.get()) send(emitter,"error",Map.of("message",failure instanceof ResponseStatusException ex
                            && ex.getReason()!=null ? ex.getReason() : "问答流中断，请稍后重试"));
                } finally {
                    emitter.complete();
                }
            }
            return null;
        });
        var heartbeat = heartbeats.scheduleAtFixedRate(() -> {
            try {
                if (live.get()) emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException disconnected) {
                live.set(false);
                task.cancel(true);
                emitter.complete();
            }
        },8,8,TimeUnit.SECONDS);
        Runnable stop = () -> {
            live.set(false);
            heartbeat.cancel(false);
            task.cancel(true);
            answers.remove(task);
        };
        emitter.onCompletion(stop);
        emitter.onTimeout(stop);
        emitter.onError(error -> stop.run());
        try {
            answers.execute(task);
        } catch (RejectedExecutionException busy) {
            stop.run();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"问答服务正在忙，请稍后重试");
        }
        return ResponseEntity.ok().header("Cache-Control","no-cache")
                .header("X-Accel-Buffering","no").body(emitter);
    }

    private static void send(SseEmitter emitter,String event,Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data,MediaType.APPLICATION_JSON));
        } catch (IOException disconnected) {
            throw new java.io.UncheckedIOException(disconnected);
        }
    }

    @GetMapping("/citations/documents/{id}")
    ApiResult<Page<Chunk>> citedDocument(@PathVariable long id, Pageable page) {
        return ApiResult.ok(knowledge.citedDocument(id,page));
    }

    @DeleteMapping("/qa/history/{id}")
    ApiResult<Void> deleteHistory(@PathVariable long id,HttpServletRequest request) {
        var user = AuthHttp.user(request);
        knowledge.deleteHistory(id,AuthHttp.fields(request),user==null?null:user.id());
        return ApiResult.ok(null);
    }

    @GetMapping("/qa/history")
    ApiResult<Page<Answer>> history(@RequestParam(required = false) Long fieldId,
            @RequestParam(defaultValue = "") String keyword, @RequestParam(required=false) java.util.UUID sessionId,
            @RequestParam(defaultValue="false") boolean grouped,@RequestParam(defaultValue="false") boolean unlinked,
            Pageable page, HttpServletRequest request) {
        var user = AuthHttp.user(request);
        if (user != null && fieldId != null) user.checkField(fieldId);
        return ApiResult.ok(knowledge.history(fieldId,keyword,page,user==null?null:user.id(),
                AuthHttp.fields(request),sessionId,grouped,unlinked));
    }
}
