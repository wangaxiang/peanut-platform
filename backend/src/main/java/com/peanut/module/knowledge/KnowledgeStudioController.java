package com.peanut.module.knowledge;

import com.peanut.common.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.UUID;

import static com.peanut.module.knowledge.KnowledgeFileImportService.*;
import static com.peanut.module.knowledge.KnowledgeTextChunks.Tags;

@RestController
@RequestMapping("/api/knowledge")
class KnowledgeStudioController {
    private final KnowledgeController access;
    private final KnowledgeDocuments documents;
    private final KnowledgeFileImportService imports;
    private final KnowledgeModelClient model;

    KnowledgeStudioController(KnowledgeController access, KnowledgeDocuments documents, KnowledgeFileImportService imports,
                              KnowledgeModelClient model) {
        this.access = access;
        this.documents = documents;
        this.imports = imports;
        this.model = model;
    }

    @GetMapping("/documents")
    ApiResult<Page<KnowledgeDocuments.Document>> documents(Pageable page, @RequestParam(defaultValue = "") String keyword,
            @RequestParam(defaultValue = "") String category,@RequestParam(defaultValue = "") String format,
                                                            HttpServletRequest request) {
        access.requireAdmin(request);
        return ApiResult.ok(documents.list(KnowledgeDocuments.page(page), keyword.strip(), category.strip(), format.strip()));
    }

    @GetMapping("/documents/{id}/chunks")
    ApiResult<Page<KnowledgeModels.Chunk>> documentChunks(@PathVariable long id, Pageable page,
            @RequestParam(defaultValue="") String keyword,@RequestParam(defaultValue="") String category,
            @RequestParam(defaultValue="") String variety,@RequestParam(defaultValue="") String growthStage,
            HttpServletRequest request) {
        access.requireAdmin(request);
        return ApiResult.ok(documents.chunks(id,KnowledgeDocuments.page(page),keyword,category,variety,growthStage));
    }

    @PutMapping("/documents/{id}/enabled")
    ApiResult<Void> enabled(@PathVariable long id,@Valid @RequestBody KnowledgeController.Enabled input,HttpServletRequest request) {
        access.requireAdmin(request);
        documents.enabled(id,input.enabled());
        return ApiResult.ok(null);
    }

    @PutMapping("/documents/{id}")
    ApiResult<Void> rename(@PathVariable long id, @Valid @RequestBody Rename body, HttpServletRequest request) {
        access.requireAdmin(request);
        documents.rename(id, body.title());
        return ApiResult.ok(null);
    }

    record DocumentSelection(@jakarta.validation.constraints.NotEmpty @jakarta.validation.constraints.Size(max=100)
                             java.util.List<@jakarta.validation.constraints.NotNull @jakarta.validation.constraints.Positive Long> ids) {}

    @PostMapping("/documents/batch-delete")
    ApiResult<Integer> deleteSelected(@Valid @RequestBody DocumentSelection selection, HttpServletRequest request) {
        access.requireAdmin(request);
        return ApiResult.ok(documents.deleteBatch(selection.ids()));
    }

    @DeleteMapping("/documents/{id}")
    ApiResult<Void> delete(@PathVariable long id, HttpServletRequest request) {
        access.requireAdmin(request);
        documents.delete(id);
        return ApiResult.ok(null);
    }

    @PostMapping(value = "/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ApiResult<JobSnapshot> upload(@RequestParam MultipartFile file, @RequestParam(defaultValue = "") String category,
                                  @RequestParam(defaultValue = "") String variety, @RequestParam(defaultValue = "") String growthStage,
                                  HttpServletRequest request) throws IOException {
        access.requireAdmin(request);
        if (file.isEmpty()) throw bad("文件为空");
        return ApiResult.ok(imports.preview(file, null, tags(category, variety, growthStage)));
    }

    @PostMapping(value = "/imports", consumes = MediaType.APPLICATION_JSON_VALUE)
    ApiResult<JobSnapshot> input(@RequestBody Input input, HttpServletRequest request) throws IOException {
        access.requireAdmin(request);
        boolean text = input.text() != null && !input.text().isBlank();
        boolean url = input.url() != null && !input.url().isBlank();
        if (text == url) throw bad("请填写正文或一个网页 URL");
        if (input.text() != null && input.text().length() > 10_000_000) throw bad("粘贴的正文超过 1000 万字");
        if (input.url() != null && input.url().length() > 2048) throw bad("网页 URL 过长");
        if (input.title() != null && input.title().length() > 200) throw bad("文档标题不能超过 200 字");
        return ApiResult.ok(imports.preview(null, input, tags(input.category(), input.variety(), input.growthStage())));
    }

    @GetMapping("/imports/{id}")
    ApiResult<JobSnapshot> status(@PathVariable UUID id, HttpServletRequest request) {
        access.requireAdmin(request);
        return ApiResult.ok(imports.status(id));
    }

    @PostMapping("/imports/{id}/confirm")
    ApiResult<JobSnapshot> confirm(@PathVariable UUID id, @RequestBody Confirm confirmation, HttpServletRequest request) {
        access.requireAdmin(request);
        return ApiResult.ok(imports.confirm(id, confirmation.overwrite()));
    }

    @PostMapping("/retrieve")
    ApiResult<KnowledgeModelClient.SearchHits> search(@Valid @RequestBody Search query, HttpServletRequest request) {
        access.requireAdmin(request);
        Tags tags = tags("", query.variety(), query.growthStage());
        return ApiResult.ok(model.search(query.question().strip(), tags.variety(), tags.growthStage()));
    }

    private static Tags tags(String category, String variety, String growthStage) {
        return new Tags(tag(category), tag(variety), tag(growthStage));
    }

    private static String tag(String value) {
        if (value == null) return "";
        if (value.length() > 100) throw bad("标签不能超过 100 字");
        return value.strip();
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    record Rename(@NotBlank @Size(max = 200) String title) {}
    record Confirm(boolean overwrite) {}
    record Search(@NotBlank @Size(max = 2000) String question, String variety, String growthStage) {}
}
