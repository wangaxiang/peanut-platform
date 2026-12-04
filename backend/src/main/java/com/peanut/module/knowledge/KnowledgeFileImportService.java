package com.peanut.module.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

import static com.peanut.module.knowledge.KnowledgeTextChunks.*;

@Service
class KnowledgeFileImportService {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeFileImportService.class);
    private static final long MAX_FILE = 100L * 1024 * 1024;
    private static final long MAX_ARCHIVE = 256L * 1024 * 1024;
    private static final int MAX_ENTRIES = 500;
    private static final int MAX_JOBS = 32;
    private static final Set<String> OCR_FORMATS = Set.of("pdf", "jpg", "jpeg", "png", "webp");
    private static final Tags NO_DEFAULTS = new Tags("", "", "");
    private final KnowledgeDocuments documents;
    private final KnowledgeModelClient model;
    private final ObjectMapper json;
    private final ConcurrentHashMap<UUID, Job> jobs = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_JOBS), Thread.ofPlatform().name("knowledge-import-", 0).factory());

    KnowledgeFileImportService(KnowledgeDocuments documents, KnowledgeModelClient model, ObjectMapper json) {
        this.documents = documents;
        this.model = model;
        this.json = json;
    }

    synchronized JobSnapshot preview(MultipartFile upload, Input input, Tags tags) throws IOException {
        if (jobs.size() >= MAX_JOBS) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "导入队列已满");
        var job = new Job(Files.createTempDirectory("peanut-kb-"));
        var source = job.directory.resolve("source");
        String filename;
        String format;
        String title = "";
        try {
            if (upload != null) {
                filename = baseName(upload.getOriginalFilename());
                format = extension(filename);
                try (var bytes = upload.getInputStream()) {
                    copy(bytes, source, MAX_FILE);
                }
            } else if (input.url() != null && !input.url().isBlank()) {
                filename = input.url().strip();
                format = "url";
            } else {
                filename = input.title() == null || input.title().isBlank() ? "粘贴的农技资料" : input.title().strip();
                format = "manual";
                title = input.title() == null ? "" : input.title();
                Files.writeString(source, input.text());
            }
            String explicitTitle = title;
            jobs.put(job.id, job);
            workers.execute(() -> parse(job, source, filename, format, explicitTitle, tags));
            return job.snapshot();
        } catch (IOException | RuntimeException error) {
            jobs.remove(job.id);
            removeFiles(job.directory);
            throw error;
        }
    }

    JobSnapshot status(UUID id) {
        return job(id).snapshot();
    }

    JobSnapshot confirm(UUID id, boolean overwrite) {
        Job job = job(id);
        synchronized (job) {
            if (!job.state.equals("ready")) {
                if (job.state.equals("importing") || job.state.equals("complete")) return job.snapshot();
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请等待解析完成");
            }
            job.setState("importing");
            try {
                workers.execute(() -> write(job, overwrite));
            } catch (RejectedExecutionException full) {
                job.setState("ready");
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "导入队列已满");
            }
            return job.snapshot();
        }
    }

    private Job job(UUID id) {
        Job job = jobs.get(id);
        if (job == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "导入预览已过期，请重新解析");
        return job;
    }

    ImportSummary importFile(MultipartFile upload) {
        Job job;
        try {
            job = new Job(Files.createTempDirectory("peanut-kb-"));
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法创建导入临时文件", error);
        }
        try {
            String filename = baseName(upload.getOriginalFilename());
            Path source = job.directory.resolve("source");
            try (var stream = upload.getInputStream()) {
                copy(stream, source, MAX_FILE);
            }
            parse(job, source, filename, extension(filename), "", NO_DEFAULTS);
            if (job.state.equals("ready")) write(job, false);
            var results = job.snapshot().files().stream()
                    .map(file -> new FileResult(file.name(), file.imported(), file.message())).toList();
            return new ImportSummary(results.stream().mapToInt(FileResult::imported).sum(),
                    (int) results.stream().filter(result -> result.message() != null).count(), results);
        } catch (IOException error) {
            return new ImportSummary(0, 1, List.of(new FileResult(baseName(upload.getOriginalFilename()), 0, "文件无法读取")));
        } finally {
            removeFiles(job.directory);
        }
    }

    private void parse(Job job, Path source, String filename, String format, String title, Tags tags) {
        try {
            if ("zip".equals(format)) {
                readZip(job, source, filename, tags);
            } else {
                if ("url".equals(format)) model.fetch(filename, source);
                parseFile(job, source, filename, format, title, tags);
            }
        } catch (Exception failure) {
            log.debug("Document parsing failed for {}", filename, failure);
            job.add(new Item(filename, format).fail(message(failure, "文件无法解析")));
        } finally {
            deleteFile(source);
        }
        if (job.items.isEmpty()) job.add(new Item(filename, format).fail("ZIP 中没有可导入的文件"));
        job.setState(job.items.stream().anyMatch(item -> item.parsed != null) ? "ready" : "complete");
    }

    private void readZip(Job job, Path source, String filename, Tags tags) throws IOException {
        long remaining = MAX_ARCHIVE;
        int count = 0;
        try (var zip = new ZipInputStream(Files.newInputStream(source))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (++count > MAX_ENTRIES) throw new IOException("ZIP 条目超过 " + MAX_ENTRIES + " 个");
                String entryName = entry.getName().replace('\\', '/');
                Path unpacked = Files.createTempFile(job.directory, "entry-", ".upload");
                try {
                    remaining -= copy(zip, unpacked, Math.min(MAX_FILE, remaining));
                    if (!entry.isDirectory() && !entryName.startsWith("__MACOSX/") && !".DS_Store".equals(baseName(entryName))) {
                        parseFile(job, unpacked, filename + " / " + entryName, extension(entryName), "", tags);
                    }
                } finally {
                    deleteFile(unpacked);
                }
            }
        }
    }

    private void parseFile(Job job, Path source, String name, String format, String title, Tags tags) throws IOException {
        var item = new Item(name, format);
        var text = Files.createTempFile(job.directory, "text-", ".utf8");
        var plan = Files.createTempFile(job.directory, "chunks-", ".jsonl");
        try {
            if (OCR_FORMATS.contains(format)) {
                model.extract(source, text, format);
            } else {
                try (var writer = Files.newBufferedWriter(text)) {
                    if (!KnowledgeDocumentText.render(source, format, writer, json)) {
                        throw new IllegalArgumentException("该文件格式不受支持，ZIP 内不支持嵌套压缩包");
                    }
                }
            }
            String filename = baseName(name);
            String documentTitle = title.isBlank() && Set.of("xlsx", "xls", "csv", "json", "jsonl").contains(format)
                    ? filename.substring(0, Math.min(filename.length(), 200)) : title;
            item.parsed = KnowledgeTextChunks.parse(text, plan, filename, documentTitle, tags, json);
            item.plan = plan;
        } catch (Exception failure) {
            log.debug("Document parsing failed for {}", name, failure);
            deleteFile(plan);
            item.fail(message(failure, "无法提取正文，请检查文件完整性"));
        } finally {
            deleteFile(text);
        }
        job.add(item);
    }

    private void write(Job job, boolean overwrite) {
        try {
            for (var item : job.items) {
                if (item.parsed == null) continue;
                try {
                    var result = documents.store(item.plan, item.name, item.format, item.parsed, overwrite,
                            done -> item.processed = done);
                    item.imported = result.imported();
                    item.skipped = result.skipped();
                } catch (Exception failure) {
                    log.warn("Knowledge document import failed for {}", item.name, failure);
                    item.processed = 0;
                    item.fail(message(failure, "文档入库失败，可重新导入此文件"));
                } finally {
                    deleteFile(item.plan);
                }
            }
        } finally {
            job.setState("complete");
        }
    }

    private static String message(Exception error, String fallback) {
        if (error instanceof ResponseStatusException http && http.getReason() != null) return http.getReason();
        if ((error instanceof IllegalArgumentException || error instanceof IOException) && error.getMessage() != null
                && error.getMessage().startsWith("ZIP 条目超过")) return error.getMessage();
        if (error instanceof IllegalArgumentException && error.getMessage() != null) return error.getMessage();
        return fallback;
    }

    private static long copy(InputStream in, Path target, long limit) throws IOException {
        try (OutputStream out = Files.newOutputStream(target)) {
            byte[] buffer = new byte[8192];
            long total = 0;
            for (int length; (length = in.read(buffer)) >= 0;) {
                total += length;
                if (total > limit) throw new IllegalArgumentException("文件或 ZIP 解压内容超过大小限制");
                out.write(buffer, 0, length);
            }
            return total;
        }
    }

    private static String baseName(String name) {
        if (name == null || name.isBlank()) return "未命名资料";
        String path = name.replace('\\', '/');
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    @Scheduled(fixedDelay = 300_000)
    void expire() {
        Instant cutoff = Instant.now().minus(Duration.ofHours(1));
        jobs.forEach((id, job) -> {
            synchronized (job) {
                if (job.finished.isBefore(cutoff) && (job.state.equals("ready") || job.state.equals("complete"))
                        && jobs.remove(id, job)) {
                    removeFiles(job.directory);
                }
            }
        });
    }

    @PreDestroy
    void close() {
        workers.shutdownNow();
        jobs.forEach((id, job) -> removeFiles(job.directory));
    }

    private static void removeFiles(Path directory) {
        try (var entries = Files.walk(directory)) {
            entries.sorted(Comparator.reverseOrder()).forEach(KnowledgeFileImportService::deleteFile);
        } catch (IOException error) {
            log.debug("Unable to remove import staging directory {}", directory, error);
        }
    }

    private static void deleteFile(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException error) {
            log.debug("Unable to remove import staging file {}", path, error);
        }
    }

    record Input(String title, String text, String url, String category, String variety, String growthStage) {}
    record ImportSummary(int successCount, int failedFiles, List<FileResult> files) {}
    record FileResult(String name, int imported, String message) {}
    record JobSnapshot(UUID id, String state, List<FilePreview> files) {}
    record FilePreview(String name, String format, String title, int chunks, List<Block> samples, Tags tags,
                       int processed, int imported, int skipped, String message) {}

    private static final class Job {
        final UUID id = UUID.randomUUID();
        final Path directory;
        final List<Item> items = new ArrayList<>();
        volatile String state = "parsing";
        Instant finished = Instant.now();

        Job(Path directory) { this.directory = directory; }

        synchronized void setState(String state) {
            finished = Instant.now();
            this.state = state;
        }

        synchronized void add(Item item) { items.add(item); }

        synchronized JobSnapshot snapshot() {
            return new JobSnapshot(id, state, items.stream().map(Item::snapshot).toList());
        }
    }

    private static final class Item {
        final String name;
        final String format;
        Parsed parsed;
        Path plan;
        volatile int processed;
        volatile int imported;
        volatile int skipped;
        volatile String error;

        Item(String name, String format) {
            this.name = name;
            this.format = format;
        }

        Item fail(String message) {
            this.error = message;
            return this;
        }

        FilePreview snapshot() {
            return new FilePreview(name, format, parsed == null ? "" : parsed.title(),
                    parsed == null ? 0 : parsed.count(), parsed == null ? List.of() : parsed.samples(),
                    parsed == null ? NO_DEFAULTS : parsed.tags(), processed, imported, skipped, error);
        }
    }
}
