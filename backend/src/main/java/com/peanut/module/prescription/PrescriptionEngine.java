package com.peanut.module.prescription;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Component
class PrescriptionEngine {
    private final RestClient client;
    private final ObjectMapper json;

    PrescriptionEngine(@Value("${ai-service.base-url}") String url,ObjectMapper json) {
        this.json=json;
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(4));
        factory.setReadTimeout(Duration.ofSeconds(60));
        client=RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    JsonNode generate(ObjectNode data) {
        return post("/prescription/generate",data,JsonNode.class);
    }

    ObjectNode calculationInput(ObjectNode row) {
        var data=json.createObjectNode();
        for (String key : java.util.List.of("map_type","source_mode","growth_stage","applicator_mode",
                "target_pest_code","water_volume_l_per_mu")) {
            if (row.hasNonNull(key)) data.set(key,row.get(key));
        }
        if (row.path("summary").hasNonNull("targetYieldKgMu"))
            data.set("target_yield_kg_mu",row.path("summary").get("targetYieldKgMu"));
        return data;
    }

    void recalculate(ObjectNode row) {
        var data=calculationInput(row);
        data.set("zones",row.get("zones"));
        var result=post("/prescription/recalculate",data,JsonNode.class).path("summary");
        if (!(result instanceof ObjectNode summary)) throw unavailable(null);
        var previous=row.path("summary");
        for (String key : java.util.List.of("targetYieldKgMu","recommendedChemical","rotationAlternatives")) {
            if (previous.has(key)) summary.set(key,previous.get(key));
        }
        row.set("summary",summary);
    }

    byte[] export(ObjectNode row) {
        var data=json.createObjectNode();
        data.set("map_type",row.get("map_type"));
        data.set("zones",row.get("zones"));
        return post("/prescription/export/shapefile",data,byte[].class);
    }

    private <T> T post(String path,ObjectNode data,Class<T> body) {
        try {
            T result=client.post().uri(path).body(data).retrieve().body(body);
            if (result==null) throw unavailable(null);
            return result;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value()==422) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "处方输入未通过空间引擎校验",e);
            throw unavailable(e);
        } catch (RestClientException e) {
            throw unavailable(e);
        }
    }

    private ResponseStatusException unavailable(Throwable e) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,"处方空间引擎暂不可用",e);
    }
}
