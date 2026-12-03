package com.peanut.module.knowledge;

import static com.peanut.module.knowledge.KnowledgeModels.*;

import com.fasterxml.jackson.databind.JsonNode;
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
        return ApiResult.ok(knowledge.answer(question));
    }

    @GetMapping("/qa/history")
    ApiResult<Page<Answer>> history(@RequestParam(required = false) Long fieldId, Pageable page, HttpServletRequest request) {
        var user = AuthHttp.user(request);
        if (user != null && user.scoped() && fieldId == null) return ApiResult.ok(Page.empty(page));
        if (user != null && fieldId != null) user.checkField(fieldId);
        return ApiResult.ok(knowledge.history(fieldId, page));
    }
}
