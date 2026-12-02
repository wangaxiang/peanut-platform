package com.peanut.module.patrol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

@Service
class PatrolDemo {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RestClient ai;

    PatrolDemo(JdbcClient jdbc,ObjectMapper json,@Value("${ai-service.base-url}") String aiUrl) {
        this.jdbc=jdbc;
        this.json=json;
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build());
        factory.setReadTimeout(Duration.ofSeconds(20));
        ai=RestClient.builder().baseUrl(aiUrl).requestFactory(factory).build();
    }

    String generate(long fieldId,long flightId) throws IOException {
        String geometry=jdbc.sql("SELECT ST_AsGeoJSON(geometry) FROM field WHERE id=:id")
                .param("id",fieldId).query(String.class).single();
        var result=ai.post().uri("/ndvi/demo").body(Map.of("field_id",fieldId,"flight_id",flightId,
                "geometry",json.readTree(geometry))).retrieve().body(JsonNode.class);
        if (result==null || !result.path("path").isTextual() || !result.path("path").asText().matches("demo/[0-9]+-[a-f0-9]{32}\\.tif")) {
            throw new IOException("Invalid demo image response");
        }
        return result.path("path").asText();
    }
}
