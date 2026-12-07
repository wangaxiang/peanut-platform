package com.peanut.module.pest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class PestDatasetExporter {
    static final List<String> CLASSES = List.of("叶斑病", "锈病", "茎腐病", "白绢病", "蚜虫", "红蜘蛛", "蛴螬", "棉铃虫");

    private final PestWorkbench workbench;
    private final PestScanService scans;
    private final ObjectMapper json;
    private final Clock clock;

    PestDatasetExporter(PestWorkbench workbench, PestScanService scans, ObjectMapper json, Clock clock) {
        this.workbench = workbench;
        this.scans = scans;
        this.json = json;
        this.clock = clock;
    }

    record Sample(long recordId, long fieldId, String image, String label, String review, String expertPestName,
                  boolean simulated, Integer width, Integer height, String annotationMode) {}

    void write(OutputStream output, List<Long> fields, boolean includeSimulated) throws IOException {
        var samples = new ArrayList<Sample>();
        var classificationOnly = new ArrayList<Sample>();
        var trainingPool = new StringBuilder();
        var snapshots = new StringBuilder();
        var correction = new ArrayList<Sample>();
        var added = new ArrayList<Sample>();
        var background = new ArrayList<Sample>();
        var counts = new LinkedHashMap<>(Map.of("agreed", 0, "revised", 0, "rejected", 0));
        try (var zip = new ZipOutputStream(output, StandardCharsets.UTF_8)) {
            text(zip, "classes.txt", String.join("\n", CLASSES) + "\n");
            var yaml = new StringBuilder("# Candidate pool. Create disjoint splits before training or evaluation.\n")
                    .append("path: .\ntrain: detection.txt\nval: null\nnames:\n");
            for (int i = 0; i < CLASSES.size(); i++) yaml.append("  ").append(i).append(": ").append(CLASSES.get(i)).append('\n');
            text(zip, "data.yaml", yaml.toString());
            long after = 0;
            while (true) {
                var batch = workbench.reviewedAfter(fields, includeSimulated, after);
                if (batch.isEmpty()) break;
                for (var item : batch) {
                    after = item.id();
                    String imageUrl = item.imageUrl();
                    if (imageUrl == null || !imageUrl.startsWith(PestScanService.IMAGE_URL)) continue;
                    Path image;
                    try {
                        image = scans.image(imageUrl.substring(PestScanService.IMAGE_URL.length()));
                    } catch (ResponseStatusException e) {
                        if (e.getStatusCode() == HttpStatus.NOT_FOUND) continue;
                        throw e;
                    } catch (NoSuchFileException missingImage) {
                        continue;
                    }
                    InputStream input;
                    try {
                        input = Files.newInputStream(image);
                    } catch (NoSuchFileException missingImage) {
                        continue;
                    }
                    String filename = image.getFileName().toString();
                    String imageEntry = "images/" + item.id() + filename.substring(filename.lastIndexOf('.'));
                    try (input) {
                        zip.putNextEntry(new ZipEntry(imageEntry));
                        input.transferTo(zip);
                        zip.closeEntry();
                    }
                    boolean rejected = "rejected".equals(item.expertStatus());
                    String labels = rejected ? "" : normalizedLabels(item);
                    String labelEntry = null;
                    String mode;
                    if (rejected || !labels.isEmpty()) {
                        labelEntry = "labels/" + item.id() + ".txt";
                        text(zip, labelEntry, labels);
                        trainingPool.append("./").append(imageEntry).append('\n');
                        mode = rejected ? "background" : "detection";
                    } else {
                        mode = "revised".equals(item.expertStatus()) ? "classificationOnly" : "unusableBoxes";
                    }
                    var sample = new Sample(item.id(), item.fieldId(), imageEntry, labelEntry, item.expertStatus(),
                            item.expertPestName(), item.simulated(), item.imageWidth(), item.imageHeight(), mode);
                    samples.add(sample);
                    counts.merge(item.expertStatus(), 1, Integer::sum);
                    if ("classificationOnly".equals(mode)) classificationOnly.add(sample);
                    else if (rejected) background.add(sample);
                    else if (labelEntry != null && item.detections().isEmpty() && !PestBoxes.effective(item).isEmpty()) added.add(sample);
                    else if (labelEntry != null && "revised".equals(item.expertStatus())) correction.add(sample);
                    appendSnapshot(snapshots, item, rejected);
                }
            }
            text(zip, "detection.txt", trainingPool.toString());
            text(zip, "env_snapshots.jsonl", snapshots.toString());
            text(zip, "manifest.json", json.writeValueAsString(Map.of("exportedAt", clock.instant().toString(),
                    "totalRecords", samples.size(), "counts", counts, "samples", samples,
                    "classificationOnly", classificationOnly, "needs_bbox_queue", classificationOnly,
                    "correction_samples", correction, "added_positives", added, "background_negatives", background)));
        }
    }

    private void appendSnapshot(StringBuilder output, PestWorkbench.Detection item, boolean rejected) throws IOException {
        var truth = new java.util.LinkedHashSet<String>();
        if (!rejected) {
            PestBoxes.effective(item).forEach(box -> truth.add(PestBoxes.name(item, box)));
            if (truth.isEmpty() && item.expertPestName() != null) truth.add(item.expertPestName());
            truth.retainAll(CLASSES);
            if (truth.isEmpty() && (item.expertBoxes() == null || !item.expertBoxes().isEmpty())) return;
        }
        var record = json.createObjectNode().put("field_id", item.fieldId()).put("record_id", item.id())
                .put("simulated", item.simulated());
        var features = record.putObject("vision_features");
        visual(features.putArray("detections"), item.detections());
        visual(features.putArray("suspectedDetections"), item.suspectedDetections());
        record.set("env_snapshot", item.envSnapshot());
        record.set("label", json.valueToTree(truth));
        output.append(json.writeValueAsString(record)).append('\n');
    }

    private static void visual(com.fasterxml.jackson.databind.node.ArrayNode output, JsonNode boxes) {
        if (boxes == null) return;
        for (JsonNode box : boxes) {
            if (!CLASSES.contains(box.path("name").asText()) || !box.path("confidence").isNumber()) continue;
            double confidence = box.path("confidence").asDouble();
            if (!Double.isFinite(confidence) || confidence < 0 || confidence > 1) continue;
            output.addObject().put("name", box.get("name").asText()).put("confidence", confidence)
                  .put("areaRatio", Math.clamp(box.path("areaRatio").asDouble(), 0, 1));
        }
    }

    static String normalizedLabels(PestWorkbench.Detection item) {
        if (item.imageWidth() == null || item.imageHeight() == null || item.imageWidth() <= 0
                || item.imageHeight() <= 0 || !PestBoxes.effective(item).isArray()) return "";
        StringBuilder rows = new StringBuilder();
        for (JsonNode box : PestBoxes.effective(item)) {
            String name = PestBoxes.name(item, box);
            int id = name == null ? -1 : CLASSES.indexOf(name);
            JsonNode bbox = box.path("bbox");
            if (id < 0 || !bbox.isArray() || bbox.size() != 4) continue;
            boolean numeric = true;
            for (JsonNode value : bbox) numeric &= value.isNumber() && Double.isFinite(value.asDouble());
            if (!numeric) continue;
            double x1 = unit(bbox.get(0).asDouble() / item.imageWidth());
            double y1 = unit(bbox.get(1).asDouble() / item.imageHeight());
            double x2 = unit(bbox.get(2).asDouble() / item.imageWidth());
            double y2 = unit(bbox.get(3).asDouble() / item.imageHeight());
            double w = x2 - x1, h = y2 - y1;
            if (w < .0000005 || h < .0000005) continue;
            rows.append(String.format(Locale.ROOT, "%d %.6f %.6f %.6f %.6f\n", id, (x1+x2)/2, (y1+y2)/2, w, h));
        }
        return rows.toString();
    }

    private static double unit(double value) {
        return Math.max(0, Math.min(1, value));
    }

    private static void text(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
