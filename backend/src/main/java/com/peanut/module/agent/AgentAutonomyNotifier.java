package com.peanut.module.agent;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class AgentAutonomyNotifier {
    private static final Logger LOG=LoggerFactory.getLogger(AgentAutonomyNotifier.class);
    private final RestClient client;
    private final String token;
    private final String webhook;
    private final ThreadPoolExecutor delivery=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(32),
            r->new Thread(r,"agent-autonomy-notifications"),(r,e)->LOG.warn("自治通知队列已满"));

    record Broadcast(long runId,long fieldId,String fieldName,String kind,String status,String title,
                     String summary,String deepLink,Long entityId,String createdAt) {
        static Broadcast from(JsonNode run,String name) {
            var metrics=run.path("metrics");
            return new Broadcast(run.path("id").asLong(),run.path("fieldId").asLong(),name,
                    metrics.path("eventKind").asText(run.path("runType").asText()),run.path("status").asText(),
                    run.path("headline").asText(),run.path("summary").asText(),metrics.path("deepLink").textValue(),
                    metrics.path("entityId").canConvertToLong()?metrics.path("entityId").longValue():null,
                    run.path("createdAt").asText());
        }
    }

    private final SimpMessagingTemplate socket;

    void broadcast(Broadcast payload) {
        for (String topic:java.util.List.of("/topic/agent/autonomy","/topic/agent/field/"+payload.fieldId()+"/autonomy")) {
            try { socket.convertAndSend(topic,payload); }
            catch (RuntimeException failure) { LOG.warn("托管播报 {} 未送达 {}",payload.runId(),topic,failure); }
        }
    }

    AgentAutonomyNotifier(SimpMessagingTemplate socket,@Value("${agent.pushplus-token:}") String token,@Value("${agent.webhook:}") String webhook) {
        this.socket=socket;
        this.token=token.strip();
        this.webhook=webhook.strip();
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.client=RestClient.builder().requestFactory(factory).build();
    }

    @PreDestroy
    void stop() { delivery.shutdownNow(); }

    void notifyMorning(JsonNode run) {
        if (token.isEmpty() && webhook.isEmpty()) return;
        boolean dispatched="AUTO_EXECUTED".equals(run.path("status").asText());
        if (!dispatched && (!"ACTION_STAGED".equals(run.path("status").asText())
                || !"high".equals(run.at("/metrics/priority").asText()))) return;
        delivery.execute(()->deliver(run,dispatched));
    }

    private void deliver(JsonNode run,boolean dispatched) {
        try {
            String title="花生晨间自主巡检";
            String detail=run.path("summary").asText();
            if (detail.length()>100) detail=detail.substring(0,100);
            String body="地块 "+run.path("fieldId").asLong()+" 已完成晨巡。"+detail.replaceAll("[。！？；]+","，")
                    .replaceAll("，$","")+"。"+(dispatched?"请等待实测回执。":"请到托管台复核。");
            if (!webhook.isEmpty()) client.post().uri(URI.create(webhook)).body(Map.of("title",title,"text",body))
                    .retrieve().toBodilessEntity();
            if (!token.isEmpty()) {
                var result=client.post().uri("https://www.pushplus.plus/send")
                        .body(Map.of("token",token,"title",title,"content",body,"template","txt"))
                        .retrieve().body(JsonNode.class);
                if (result==null || result.path("code").asInt()!=200) LOG.warn("PushPlus 未接受自治通知");
            }
        } catch (RuntimeException failure) {
            LOG.warn("自治通知未送达：{}",failure.getClass().getSimpleName());
        }
    }
}
