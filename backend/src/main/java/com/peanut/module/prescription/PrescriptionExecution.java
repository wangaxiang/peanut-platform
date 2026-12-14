package com.peanut.module.prescription;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.field.Agronomy;
import com.peanut.module.field.FarmEventRequest;
import com.peanut.module.field.FarmEventService;
import com.peanut.module.field.FarmEventType;
import com.peanut.module.patrol.PatrolMqtt;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PrescriptionExecution {
    private static final Logger LOG=LoggerFactory.getLogger(PrescriptionExecution.class);
    private static final Set<String> ACTIVE=Set.of("confirmed","executing");
    private final PrescriptionStore store;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final FarmEventService events;
    private final ApplicationEventPublisher publisher;
    private final PatrolMqtt mqtt;
    private final Clock clock;
    private final boolean mqttWriteFarmEvent;

    record Notice(long prescriptionId,long fieldId,String status,int executionProgress,boolean simulated) {}

    PrescriptionExecution(PrescriptionStore store,JdbcClient jdbc,ObjectMapper json,FarmEventService events,
                          ApplicationEventPublisher publisher,PatrolMqtt mqtt,Clock clock,
                          @Value("${prescription.mqtt.write-farm-event:true}") boolean mqttWriteFarmEvent) {
        this.store=store;
        this.jdbc=jdbc;
        this.json=json;
        this.events=events;
        this.publisher=publisher;
        this.mqtt=mqtt;
        this.clock=clock;
        this.mqttWriteFarmEvent=mqttWriteFarmEvent;
    }

    ObjectNode requireDevice(ObjectNode row,Long id) {
        var device=store.device(id,true);
        if (!suitable(row,device) || !device.path("online").asBoolean())
            throw PrescriptionAccess.conflict("设备须绑定当前地块、启用、在线且支持此处方类型");
        return device;
    }

    private boolean suitable(ObjectNode row,ObjectNode device) {
        if (device==null || device.path("field_id").asLong()!=row.path("field_id").asLong()
                || !"active".equals(device.path("status").asText())
                || !Set.of("sprayer_drone","variable_spreader").contains(device.path("device_type").asText())) return false;
        return device.path("capabilities").path("prescription_"+row.path("map_type").asText()).asBoolean();
    }

    ObjectNode confirm(ObjectNode row,PrescriptionApi.Confirm data,ObjectNode device,String actor) {
        long id=row.path("id").longValue();
        boolean simulated=device!=null && "simulated".equals(device.path("access_mode").asText());
        var actual=json.createObjectNode().put("simulated",simulated);
        jdbc.sql("""
                UPDATE prescription_map SET status='confirmed', confirmed_at=now(),confirmed_by=:actor,
                    device_id=:device,execution_mode=:mode,execution_progress=0,guardrails=CAST(:guardrails AS jsonb),
                    actual_summary=CAST(:actual AS jsonb),updated_at=now()
                WHERE id=:id
                """).param("id",id).param("actor",actor).param("device",data.deviceId()).param("mode",data.executionMode())
                .param("guardrails",row.get("guardrails").toString()).param("actual",actual.toString()).update();
        var payload=json.createObjectNode().put("executionMode",data.executionMode())
                .put("acknowledgeWarnings",data.acknowledgeWarnings()).put("simulated",simulated)
                .put("deviceId",data.deviceId());
        if (data.overrideBlockReason()!=null && !data.overrideBlockReason().isBlank())
            payload.put("overrideBlockReason",data.overrideBlockReason().strip());
        store.log(id,"confirmed","draft","confirmed",actor,payload);
        notice(row,"confirmed",0,simulated);
        return store.detail(store.require(id,false));
    }

    ObjectNode manual(ObjectNode row,PrescriptionApi.Complete data,String actor) {
        return finish(row,data.actualAmount(),data.operator(),data.remark(),!Boolean.FALSE.equals(data.writeFarmEvent()),
                false,actor,json.createObjectNode());
    }

    ObjectNode cancel(ObjectNode row,String actor) {
        long id=row.path("id").longValue();
        if ("confirmed".equals(row.path("status").asText()) && dispatched(id)) {
            var device=store.device(row.path("device_id").longValue(),true);
            if (device==null) throw PrescriptionAccess.conflict("执行设备不可用，无法取消已发出的指令");
            try {
                mqtt.publishPrescription(device.path("device_sn").asText(),json.createObjectNode()
                        .put("prescriptionId",id).put("action","cancel"));
            } catch (org.eclipse.paho.client.mqttv3.MqttException | com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"撤销指令未确认发送",e);
            }
        }
        jdbc.sql("UPDATE prescription_map SET status='cancelled',updated_at=now() WHERE id=:id").param("id",id).update();
        store.log(id,"cancelled",row.path("status").asText(),"cancelled",actor,
                json.createObjectNode().put("simulated",simulated(row)));
        notice(row,"cancelled",row.path("execution_progress").asInt(),simulated(row));
        return store.detail(store.require(id,false));
    }

    List<Long> pending(boolean simulation) {
        return jdbc.sql("""
                SELECT p.id FROM prescription_map p WHERE p.execution_mode='mqtt_device'
                AND COALESCE(p.actual_summary->>'simulated'='true',false)=:simulation
                AND (p.status='confirmed' AND NOT EXISTS (
                        SELECT 1 FROM prescription_execution_log l WHERE l.prescription_id=p.id AND l.event_type='command_sent')
                     OR p.status='executing' AND :simulation)
                ORDER BY p.confirmed_at,p.id LIMIT 100
                """).param("simulation",simulation).query(Long.class).list();
    }

    @Transactional
    public void dispatch(long id) {
        var row=store.require(id,true);
        if (!activeMqtt(row)) return;
        jdbc.sql("SELECT id FROM field WHERE id=:field FOR UPDATE").param("field",row.required("field_id").longValue())
                .query(Long.class).single();
        var device=store.device(row.hasNonNull("device_id")?row.path("device_id").longValue():null,true);
        if (!suitable(row,device) || simulated(row)!= "simulated".equals(device.path("access_mode").asText())) {
            fail(row,"执行设备已解绑或配置已变更","system");
            return;
        }
        if (simulated(row)) {
            long elapsed=Duration.between(OffsetDateTime.parse(row.path("confirmed_at").asText()).toInstant(),clock.instant()).toMillis();
            int prior=row.path("execution_progress").asInt();
            if (elapsed>=1800 && prior<25) progress(row,25,"accepted","simulator");
            else if (elapsed>=4000 && prior<65) progress(row,65,"executing","simulator");
            else if (elapsed>=7000 && prior>=65) finish(row,plannedAmount(row),"模拟作业机",null,mqttWriteFarmEvent,true,
                    "simulator",json.createObjectNode());
            return;
        }
        if (!"confirmed".equals(row.path("status").asText()) || dispatched(id)) return;
        if (!device.path("online").asBoolean()) {
            fail(row,"执行设备离线，未下发指令","system");
            return;
        }
        var command=json.createObjectNode().put("action","start").put("prescriptionId",id)
                .put("fieldId",row.path("field_id").asLong()).put("mapType",row.path("map_type").asText())
                .put("chemicalName",row.path("chemical_name").textValue()).put("issuedAt",clock.instant().toString());
        command.set("zones",row.get("zones"));
        try {
            mqtt.publishPrescription(device.path("device_sn").asText(),command);
        } catch (org.eclipse.paho.client.mqttv3.MqttException | com.fasterxml.jackson.core.JsonProcessingException e) {
            LOG.warn("Prescription {} MQTT publication failed: {}",id,e.getMessage());
            fail(row,"MQTT 作业指令发送失败，请核对设备状态","system");
            return;
        }
        store.log(id,"command_sent","confirmed","confirmed","system",
                json.createObjectNode().put("deviceSn",device.path("device_sn").asText()).put("qos",1));
    }

    private boolean dispatched(long id) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM prescription_execution_log WHERE prescription_id=:id AND event_type='command_sent')
                """).param("id",id).query(Boolean.class).single();
    }

    @EventListener
    @Transactional
    public void receive(PatrolMqtt.PrescriptionReceipt event) {
        var payload=event.payload();
        var id=payload.path("prescriptionId");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue()<=0) return;
        String phase=payload.path("status").asText();
        if (!Set.of("accepted","executing","executed","failed").contains(phase)) return;
        var row=jdbc.sql("""
                SELECT to_jsonb(p)::text FROM prescription_map p JOIN patrol_device d ON d.id=p.device_id
                WHERE p.id=:id AND p.execution_mode='mqtt_device' AND p.status IN ('confirmed','executing')
                  AND d.device_sn=:serial AND d.field_id=p.field_id AND d.access_mode='real'
                  AND p.actual_summary->>'simulated' IS DISTINCT FROM 'true'
                FOR UPDATE OF p
                """).param("id",id.longValue()).param("serial",event.serial())
                .query((rs,n)->store.object(rs.getString(1))).optional().orElse(null);
        if (row==null || !dispatched(id.longValue())) return;
        String actor=event.serial();
        switch (phase) {
            case "accepted","executing" -> {
                var progress=payload.path("progress");
                if (!progress.isMissingNode() && (!progress.isIntegralNumber() || !progress.canConvertToInt()
                        || progress.intValue()<0 || progress.intValue()>100)) return;
                progress(row,Math.min(99,progress.asInt()),phase,actor);
            }
            case "executed" -> {
                var actual=payload.path("actualSummary");
                if (!actual.isMissingNode() && !actual.isObject()) return;
                var amount=actual.path("actualAmount");
                if (!amount.isMissingNode() && (!amount.isNumber() || !Double.isFinite(amount.asDouble())
                        || amount.asDouble()<0 || amount.asDouble()>99999999.99)) return;
                finish(row,amount.isNumber()?amount.decimalValue():null,actor,null,mqttWriteFarmEvent,false,actor,actual);
            }
            case "failed" -> {
                String reason=payload.path("failureReason").asText("设备报告作业失败").strip();
                fail(row,reason.isEmpty()?"设备报告作业失败":reason.substring(0,Math.min(reason.length(),4000)),actor);
            }
            default -> throw new IllegalStateException("Unhandled prescription status");
        }
    }

    private boolean activeMqtt(ObjectNode row) {
        return "mqtt_device".equals(row.path("execution_mode").asText()) && ACTIVE.contains(row.path("status").asText());
    }

    private boolean simulated(ObjectNode row) {
        return row.path("actual_summary").path("simulated").asBoolean();
    }

    private void progress(ObjectNode row,int reported,String phase,String actor) {
        long id=row.path("id").longValue();
        String from=row.path("status").asText();
        int prior=row.path("execution_progress").asInt();
        int progress=Math.max(prior,reported);
        if ("executing".equals(from) && progress==prior) return;
        jdbc.sql("""
                UPDATE prescription_map SET status='executing',execution_progress=:progress,updated_at=now() WHERE id=:id
                """).param("progress",progress).param("id",id).update();
        store.log(id,phase,from,"executing",actor,json.createObjectNode().put("progress",progress).put("simulated",simulated(row)));
        notice(row,"executing",progress,simulated(row));
    }

    private void fail(ObjectNode row,String reason,String actor) {
        long id=row.path("id").longValue();
        jdbc.sql("UPDATE prescription_map SET status='failed',failure_reason=:reason,updated_at=now() WHERE id=:id")
                .param("reason",reason).param("id",id).update();
        store.log(id,"failed",row.path("status").asText(),"failed",actor,
                json.createObjectNode().put("reason",reason).put("simulated",simulated(row)));
        notice(row,"failed",row.path("execution_progress").asInt(),simulated(row));
    }

    private ObjectNode finish(ObjectNode row,BigDecimal amount,String operator,String remark,boolean writeEvent,
                              boolean simulated,String actor,JsonNode details) {
        long id=row.path("id").longValue();
        long field=row.path("field_id").longValue();
        String type=row.path("map_type").asText();
        String who=operator==null||operator.isBlank()?actor:operator.strip();
        String unit="spray".equals(type)?("g/亩".equals(row.path("summary").path("dose_unit").asText())?"g":"mL"):"kg";
        var actual=details instanceof ObjectNode node?node.deepCopy():json.createObjectNode();
        var coverage=actual.get("coverageMu");
        if (coverage!=null && (!coverage.isNumber() || !Double.isFinite(coverage.asDouble()) || coverage.asDouble()<0))
            actual.remove("coverageMu");
        actual.put("simulated",simulated).put("operator",who).put("remark",remark).put("actualAmount",amount)
                .put("unit",unit).put("writeFarmEvent",writeEvent);
        Long farmId=row.hasNonNull("farm_event_id")?row.path("farm_event_id").longValue():null;
        if (writeEvent && farmId==null) {
            String chemical=row.path("chemical_name").textValue();
            String note=(simulated?"【模拟执行】":"")+"处方 #"+id+(chemical==null||chemical.isBlank()?"":" · "+chemical)
                    +(remark==null||remark.isBlank()?"":" · "+remark.strip());
            BigDecimal reported=amount==null?null:amount.setScale(2,RoundingMode.HALF_UP);
            if (reported!=null && reported.signum()==0) reported=null;
            var event=events.create(field,new FarmEventRequest(FarmEventType.fromValue(type),LocalDate.now(clock.withZone(Agronomy.ZONE)),
                    who.substring(0,Math.min(who.length(),50)),reported,reported==null?null:unit,note));
            farmId=event.getId();
        }
        jdbc.sql("""
                UPDATE prescription_map SET status='executed',executed_at=now(),execution_progress=100,
                    actual_summary=CAST(:actual AS jsonb),farm_event_id=:farm,updated_at=now() WHERE id=:id
                """).param("actual",actual.toString()).param("farm",farmId).param("id",id).update();
        store.log(id,"executed",row.path("status").asText(),"executed",actor,actual.deepCopy().put("farmEventId",farmId));
        notice(row,"executed",100,simulated);
        return store.detail(store.require(id,false));
    }

    private BigDecimal plannedAmount(JsonNode row) {
        var summary=row.path("summary");
        if ("spray".equals(row.path("map_type").asText())) return summary.path("total_dose").decimalValue();
        BigDecimal total=BigDecimal.ZERO;
        for (var product:summary.path("commercial_fertilizers")) total=total.add(product.path("total_kg").decimalValue());
        return total;
    }

    private void notice(JsonNode row,String status,int progress,boolean simulated) {
        publisher.publishEvent(new Notice(row.path("id").longValue(),row.path("field_id").longValue(),status,progress,simulated));
    }
}

@org.springframework.stereotype.Component
class PrescriptionExecutionWorker {
    private static final Logger LOG=LoggerFactory.getLogger(PrescriptionExecutionWorker.class);
    private final PrescriptionExecution execution;
    private final SimpMessagingTemplate messaging;

    PrescriptionExecutionWorker(PrescriptionExecution execution,SimpMessagingTemplate messaging) {
        this.execution=execution;
        this.messaging=messaging;
    }

    @Scheduled(fixedDelay=300)
    void dispatch() {
        advance(false);
    }

    @Scheduled(fixedDelay=300)
    void simulate() {
        advance(true);
    }

    private void advance(boolean simulation) {
        for (long id:execution.pending(simulation)) {
            try {
                execution.dispatch(id);
            } catch (RuntimeException e) {
                LOG.warn("Unable to advance prescription {}",id,e);
            }
        }
    }

    @TransactionalEventListener
    void broadcast(PrescriptionExecution.Notice notice) {
        messaging.convertAndSend("/topic/field/"+notice.fieldId()+"/status",notice);
    }
}
