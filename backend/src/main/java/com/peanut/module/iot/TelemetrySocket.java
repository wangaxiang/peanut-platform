package com.peanut.module.iot;

import com.peanut.module.patrol.PatrolDeviceService;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

@Configuration
@EnableWebSocketMessageBroker
class TelemetrySocket implements WebSocketMessageBrokerConfigurer, ApplicationListener<SessionDisconnectEvent> {
    private static final Pattern AUTONOMY=Pattern.compile("/topic/agent/field/([0-9]{1,18})/autonomy");
    private static final Pattern FIELD=Pattern.compile("/topic/iot/field/([0-9]{1,18})/telemetry");
    private static final Pattern DEVICE=Pattern.compile("/topic/iot/device/([0-9]{1,18})/status");
    private static final Pattern FIELD_ALERTS=Pattern.compile("/topic/iot/field/([0-9]{1,18})/alerts");
    private static final Pattern FIELD_STATUS=Pattern.compile("/topic/field/([0-9]{1,18})/status");
    private final IotAccess access;
    private final PatrolDeviceService devices;
    private record Session(String authorization) {}
    private final Map<String,Session> sessions=new ConcurrentHashMap<>();

    TelemetrySocket(IotAccess access,PatrolDeviceService devices) {
        this.access=access;
        this.devices=devices;
    }

    @Override public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws/iot");
    }

    @Override public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic/iot","/topic/field","/topic/agent");
    }

    @Override public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new ChannelInterceptor() {
            @Override public Message<?> preSend(Message<?> message, MessageChannel channel) {
                var headers=MessageHeaderAccessor.getAccessor(message,StompHeaderAccessor.class);
                if (headers==null || headers.getCommand()==null) return message;
                String session=headers.getSessionId();
                if (headers.getCommand()==StompCommand.CONNECT || headers.getCommand()==StompCommand.STOMP) {
                    String authorization=headers.getFirstNativeHeader("Authorization");
                    access.actor(authorization);
                    sessions.put(session,new Session(authorization));
                } else if (headers.getCommand()==StompCommand.SUBSCRIBE) {
                    var actor=sessionActor(session);
                    if (actor==null || !permitted(actor,headers.getDestination())) throw IotCatalog.bad("无权订阅此遥测主题");
                } else if (headers.getCommand()==StompCommand.SEND) {
                    throw IotCatalog.bad("遥测 WebSocket 只允许订阅");
                }
                return message;
            }
        });
    }

    @Override public void configureClientOutboundChannel(ChannelRegistration registration) {
        registration.interceptors(new ChannelInterceptor() {
            @Override public Message<?> preSend(Message<?> message,MessageChannel channel) {
                var headers=message.getHeaders();
                if (headers.get("simpMessageType")!=SimpMessageType.MESSAGE) return message;
                var actor=sessionActor((String)headers.get("simpSessionId"));
                return actor!=null && permitted(actor,(String)headers.get("simpDestination"))?message:null;
            }
        });
    }

    private IotAccess.Actor sessionActor(String id) {
        var session=id==null?null:sessions.get(id);
        if (session==null) return null;
        try {
            return access.actor(session.authorization());
        } catch (org.springframework.web.server.ResponseStatusException error) {
            if (error.getStatusCode()!=org.springframework.http.HttpStatus.UNAUTHORIZED) throw error;
            sessions.remove(id,session);
            return null;
        }
    }

    private boolean permitted(IotAccess.Actor actor,String destination) {
        if (destination==null) return false;
        if ("/topic/iot/alerts".equals(destination)) return actor.fields()==null;
        if ("/topic/agent/autonomy".equals(destination)) return actor.fields()==null;
        var autonomy=AUTONOMY.matcher(destination);
        if (autonomy.matches()) return actor.fields()==null || actor.fields().contains(Long.valueOf(autonomy.group(1)));
        var field=FIELD.matcher(destination);
        if (field.matches()) return actor.fields()==null || actor.fields().contains(Long.valueOf(field.group(1)));
        var alerts=FIELD_ALERTS.matcher(destination);
        if (alerts.matches()) return actor.fields()==null || actor.fields().contains(Long.valueOf(alerts.group(1)));
        var status=FIELD_STATUS.matcher(destination);
        if (status.matches()) return actor.fields()==null || actor.fields().contains(Long.valueOf(status.group(1)));
        var device=DEVICE.matcher(destination);
        if (!device.matches()) return false;
        if (actor.fields()==null) return true;
        return actor.canAccessField(devices.get(Long.parseLong(device.group(1))).fieldId());
    }

    @Override public void onApplicationEvent(SessionDisconnectEvent event) {
        sessions.remove(event.getSessionId());
    }
}

@org.springframework.stereotype.Component
class TelemetryBroadcast {
    record Notice(long deviceId, Long fieldId, boolean online, Instant lastSeenAt, Instant lastTelemetryAt,
            com.fasterxml.jackson.databind.JsonNode metrics) {}
    private final SimpMessagingTemplate messaging;
    private final PatrolDeviceService devices;

    TelemetryBroadcast(SimpMessagingTemplate messaging,PatrolDeviceService devices) {
        this.messaging=messaging;
        this.devices=devices;
    }

    @TransactionalEventListener(fallbackExecution=true)
    void publish(PatrolDeviceService.StatusChanged change) {
        var row=devices.get(change.id());
        var notice=new Notice(row.id(),row.fieldId(),row.online(),row.lastSeenAt(),row.lastTelemetryAt(),row.latestMetrics());
        messaging.convertAndSend("/topic/iot/device/"+row.id()+"/status",notice);
        if (row.fieldId()!=null) messaging.convertAndSend("/topic/iot/field/"+row.fieldId()+"/telemetry",notice);
    }

    @TransactionalEventListener
    void publishAlert(AlertEngine.Changed change) {
        messaging.convertAndSend("/topic/iot/alerts",change);
        if (change.fieldId()!=null) messaging.convertAndSend("/topic/iot/field/"+change.fieldId()+"/alerts",change);
    }
}
