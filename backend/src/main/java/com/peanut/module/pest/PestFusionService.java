package com.peanut.module.pest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
class PestFusionService {
    private static final Logger LOG = LoggerFactory.getLogger(PestFusionService.class);
    private final RestClient client;
    private final ObjectMapper json;

    PestFusionService(ObjectMapper json, @Value("${ai-service.base-url}") String url) {
        this.json = json;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        client = RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    JsonNode rescore(JsonNode detected, JsonNode suspected, ObjectNode snapshot) {
        ObjectNode request = json.createObjectNode();
        request.set("detections", evidence(detected));
        request.set("suspectedDetections", evidence(suspected));
        request.set("envSnapshot", snapshot);
        try {
            JsonNode result = client.post().uri("/pest/fusion/rescore").body(request).retrieve().body(JsonNode.class);
            if (result != null && result.path("candidates").isArray()
                    && result.path("agronomicConflict").isBoolean() && result.path("needsReview").isBoolean()
                    && result.path("summary").isTextual()
                    && Set.of("bayesian_prior", "learned_mlp").contains(result.path("fusionMode").asText())) {
                return result;
            }
        } catch (RestClientException failure) {
            LOG.debug("Remote agronomic fusion unavailable", failure);
        }
        return fallback(request);
    }

    private ArrayNode evidence(JsonNode boxes) {
        var selected = json.createArrayNode();
        for (JsonNode box : boxes) {
            if (!box.path("name").isTextual() || !box.path("confidence").isNumber()) continue;
            var copy = selected.addObject();
            copy.set("name", box.get("name"));
            copy.set("confidence", box.get("confidence"));
            if (box.path("areaRatio").isNumber()) copy.put("areaRatio", Math.clamp(box.path("areaRatio").asDouble(), 0, 1));
        }
        return selected;
    }

    private JsonNode fallback(ObjectNode request) {
        JsonNode env = request.path("envSnapshot");
        var rows = new LinkedHashMap<String, ObjectNode>();
        for (String key : new String[]{"detections", "suspectedDetections"}) {
            String tier = key.equals("detections") ? "confirmed" : "suspected";
            for (JsonNode box : request.path(key)) {
                String name = box.path("name").asText();
                double vision = box.path("confidence").asDouble();
                var row = rows.computeIfAbsent(tier + name, ignored -> json.createObjectNode()
                        .put("name", name).put("visionTier", tier).put("count", 0).put("areaRatio", 0));
                vision = Math.max(vision, row.path("visionConf").asDouble());
                boolean conflict = vision >= .72 && PestAgronomicCheck.contradicts(env.path("growthStage").asText(), name,
                        number(env, "humidityPct"), env.path("consecutiveRain").asBoolean());
                var check = PestAgronomicCheck.assess(env.path("growthStage").asText(), Set.of(name), vision, "unreviewed",
                        number(env, "temperatureC"), number(env, "humidityPct"), number(env, "leafWetnessPct"),
                        env.path("rainForecast").asBoolean(), env.path("consecutiveRain").asBoolean());
                row.put("visionConf", vision).put("fusedConf", vision).put("tier", conflict ? "confirmed" : tier)
                        .putNull("envSupport").put("agronomicConflict", conflict)
                        .put("count", row.path("count").asInt() + 1)
                        .put("areaRatio", Math.min(1, row.path("areaRatio").asDouble() + box.path("areaRatio").asDouble()))
                        .put("promotedCaution", false).put("reason", check.summary());
            }
        }
        var sorted = rows.values().stream()
                .sorted(Comparator.comparingDouble((ObjectNode node) -> node.path("visionConf").asDouble()).reversed()).toList();
        boolean conflict = sorted.stream().anyMatch(row -> row.path("agronomicConflict").asBoolean());
        boolean review = conflict || sorted.stream().anyMatch(row -> row.path("visionTier").asText().equals("suspected"));
        String summary = conflict ? "视觉与农艺冲突 · 建议专家复核" : "融合服务不可用，已保留原视觉分数并执行本地农艺核验";
        var output = json.createObjectNode().put("fusionMode", "local_agronomic_check")
                .put("agronomicConflict", conflict).put("needsReview", review).put("summary", summary)
                .put("explanation", summary).put("fallback", true);
        output.putArray("candidates").addAll(sorted);
        return output;
    }

    static Double number(JsonNode env, String key) {
        return env.path(key).isNumber() ? env.path(key).asDouble() : null;
    }
}
