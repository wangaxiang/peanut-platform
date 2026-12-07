package com.peanut.module.pest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Service
class PestPriorityService {
    static final int HIGH = 60;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RestClient ai;
    private Set<String> weak = Set.of();
    private Instant refreshAt = Instant.EPOCH;

    PestPriorityService(JdbcClient jdbc, ObjectMapper json, @Value("${ai-service.base-url}") String url) {
        this.jdbc = jdbc;
        this.json = json;
        var http = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build());
        http.setReadTimeout(Duration.ofMillis(750));
        ai = RestClient.builder().baseUrl(url).requestFactory(http).build();
    }

    private synchronized Set<String> weakClasses() {
        if (Instant.now().isBefore(refreshAt)) return weak;
        refreshAt = Instant.now().plusSeconds(90);
        try {
            var data = ai.get().uri("/pest/model-status").retrieve().body(JsonNode.class);
            var found = new HashSet<String>();
            if (data != null) data.path("metrics").path("perClass").forEach(item -> {
                if (item.path("ap50").isNumber() && item.path("ap50").asDouble() < .70)
                    found.add(item.path("name").asText());
            });
            weak = Set.copyOf(found);
        } catch (RestClientException unavailable) {
            // Global model metrics are optional and the last successful values remain usable.
        }
        return weak;
    }

    private record Profile(Map<String, Long> classes, Set<Long> reviewedFields, Set<String> weak) {}
    record Score(double value, List<String> reasons) {}
    private record ReviewItem(long id, Map<String, Object> data, Score score, Long hash) {}

    private Profile profile(List<Long> fields) {
        var scope = PestWorkbench.scope(fields);
        var counts = new HashMap<String, Long>();
        var seen = new HashSet<Long>();
        jdbc.sql("""
                SELECT field_id, name, count(*) AS total FROM (
                  SELECT DISTINCT id, field_id, COALESCE(CASE WHEN expert_boxes IS NULL THEN expert_pest_name END, box->>'name') AS name
                  FROM pest_detection LEFT JOIN LATERAL jsonb_array_elements(
                    COALESCE(expert_boxes, CASE WHEN jsonb_typeof(detections)='array' THEN detections ELSE '[]'::jsonb END)
                  ) box ON true
                """ + scope.where() + """
                  AND expert_status IN ('agreed','revised') AND NOT is_simulated
                ) reviewed GROUP BY field_id,name
                """).params(scope.params()).query((rs,n) -> {
                    seen.add(rs.getLong("field_id"));
                    String name = rs.getString("name");
                    if (name != null) counts.merge(name, rs.getLong("total"), Long::sum);
                    return name;
                }).list();
        return new Profile(counts, seen, weakClasses());
    }

    Score score(long field, boolean simulated, String source, JsonNode boxes, JsonNode suspected,
            JsonNode fusion, Double uncertainty, Double tta) {
        return score(field, simulated, source, boxes, suspected, fusion, uncertainty, tta, profile(List.of(field)));
    }

    private Score score(long field, boolean simulated, String source, JsonNode boxes, JsonNode suspected,
            JsonNode fusion, Double uncertainty, Double tta, Profile profile) {
        List<String> reasons = new ArrayList<>();
        double score = 22 * signal(uncertainty) + 13 * signal(tta);
        if (signal(uncertainty) > 0) reasons.add("模型不确定性");
        if (signal(tta) > 0) reasons.add("亮度扰动出现分歧");
        if (fusion != null && fusion.path("agronomicConflict").asBoolean()) {
            score += 35;
            reasons.add("视觉与农艺冲突");
        } else if (fusion != null && java.util.stream.StreamSupport.stream(fusion.path("candidates").spliterator(), false)
                .anyMatch(row -> row.path("promotedCaution").asBoolean())) {
            score += 24;
            reasons.add("高发条件下的疑似病灶");
        }
        Set<String> names = new HashSet<>();
        boxes.forEach(box -> names.add(box.path("name").asText()));
        suspected.forEach(box -> names.add(box.path("name").asText()));
        if (names.stream().filter(PestDatasetExporter.CLASSES::contains)
                .anyMatch(name -> profile.weak.contains(name) || profile.classes.getOrDefault(name, 0L) < 5)) {
            score += 18;
            reasons.add("类别样本稀缺或 AP50 偏低");
        }
        if (!simulated) {
            score += 8;
            reasons.add("真实采样");
            if (!profile.reviewedFields.contains(field)) { score += 7; reasons.add("地块复核覆盖不足"); }
            if ("flight".equals(source)) { score += 4; reasons.add("无人机航拍"); }
        }
        return new Score(Math.min(100, Math.round(score * 10)/10.0), reasons);
    }

    private static double signal(Double value) {
        return value == null || !Double.isFinite(value) ? 0 : Math.clamp(value, 0, 1);
    }

    List<Map<String, Object>> queue(HttpServletRequest request, Long field, boolean simulated, int limit) {
        if (limit < 1 || limit > 100) throw PestScanService.bad("limit 必须在 1 到 100 之间");
        List<Long> fields = PestWorkbench.fields(request, field);
        var scope = PestWorkbench.scope(fields);
        Profile profile = profile(fields);
        var items = jdbc.sql("""
                SELECT id,field_id,source,image_url,is_simulated,created_at,image_phash,
                       detections,suspected_detections,fusion_result,uncertainty_score,tta_disagreement
                FROM pest_detection
                """ + scope.where() + " AND expert_status='unreviewed' AND (:demo OR NOT is_simulated)")
                .params(scope.params()).param("demo", simulated).query().listOfRows().stream().map(row -> {
                    long id = ((Number) row.get("id")).longValue();
                    long fieldId = ((Number) row.get("field_id")).longValue();
                    var boxes = tree(row.get("detections"));
                    var suspected = tree(row.get("suspected_detections"));
                    var fusion = tree(row.get("fusion_result"));
                    var score = score(fieldId, Boolean.TRUE.equals(row.get("is_simulated")), (String) row.get("source"),
                            boxes, suspected, fusion, (Double) row.get("uncertainty_score"),
                            (Double) row.get("tta_disagreement"), profile);
                    var output = new LinkedHashMap<String, Object>();
                    output.put("id", id); output.put("fieldId", fieldId);
                    output.put("imageUrl", row.get("image_url")); output.put("source", row.get("source"));
                    output.put("isSimulated", row.get("is_simulated")); output.put("createdAt", row.get("created_at"));
                    output.put("detections", boxes); output.put("suspectedDetections", suspected);
                    output.put("priorityScore", score.value); output.put("priorityReasons", score.reasons);
                    return new ReviewItem(id, output, score, hash((String) row.get("image_phash")));
                }).sorted(Comparator.comparingDouble((ReviewItem item) -> item.score.value).reversed()
                        .thenComparing(Comparator.comparingLong(ReviewItem::id).reversed())).toList();
        var heads = new ArrayList<ReviewItem>();
        var members = new HashMap<Long, List<Long>>();
        for (var item : items) {
            var representative = heads.stream().filter(head -> similar(head.hash, item.hash)).findFirst();
            if (representative.isPresent()) {
                members.get(representative.get().id).add(item.id);
            } else if (heads.size() < limit) {
                heads.add(item);
                members.put(item.id, new ArrayList<>());
            }
        }
        return heads.stream().map(head -> {
            head.data.put("similarIds", members.get(head.id));
            head.data.put("similarCount", members.get(head.id).size());
            return head.data;
        }).toList();
    }

    private JsonNode tree(Object data) {
        if (data == null) return json.createArrayNode();
        try { return json.readTree(data.toString()); }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored pest JSON", error);
        }
    }

    static Long hash(String value) {
        return value != null && value.matches("[0-9a-fA-F]{16}") ? Long.parseUnsignedLong(value, 16) : null;
    }

    static boolean similar(Long first, Long second) {
        return first != null && second != null && Long.bitCount(first ^ second) <= 6;
    }
}
