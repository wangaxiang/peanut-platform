package com.peanut.module.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.agent.AgentAutonomyService;
import com.peanut.module.patrol.PatrolDevice;
import com.peanut.module.patrol.PatrolDeviceService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class AlertEngine {
    record Changed(long alertId,Long fieldId) {}
    record Signal(Instant time,Double value,boolean breached,boolean recovered,int count) {}
    record State(Instant since,Instant sampleAt,Double sampleValue,int count,Instant lastFired) {}
    private record Open(long id,Long fieldId) {}
    private static final Logger LOG=LoggerFactory.getLogger(AlertEngine.class);
    private static final Set<String> CLOCK_RULES=Set.of("offline","data_timeout","fault");
    private final JdbcClient jdbc;
    private final PatrolDeviceService devices;
    private final IotCatalog catalog;
    private final AlertRules rules;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate transaction;

    AlertEngine(JdbcClient jdbc,PatrolDeviceService devices,IotCatalog catalog,AlertRules rules,ObjectMapper json,
            ApplicationEventPublisher events,PlatformTransactionManager manager) {
        this.jdbc=jdbc;
        this.devices=devices;
        this.catalog=catalog;
        this.rules=rules;
        this.json=json;
        this.events=events;
        this.transaction=new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener(fallbackExecution=true)
    void onDeviceEvent(PatrolDeviceService.StatusChanged change) {
        evaluateSafely(change.id());
    }

    @Scheduled(fixedDelayString="${iot.alerts.scan-ms:5000}")
    void scan() {
        jdbc.sql("""
                SELECT d.id FROM patrol_device d
                WHERE d.status='active' AND d.last_seen_at IS NOT NULL AND EXISTS (
                  SELECT 1 FROM iot_threshold_rule r WHERE r.enabled AND r.source_scope=d.access_mode AND (
                    r.scope_type='global' OR r.device_type_code=d.device_type OR r.device_id=d.id))
                ORDER BY d.id
                """).query(Long.class).list().forEach(this::evaluateSafely);
    }

    private void evaluateSafely(long deviceId) {
        try {
            transaction.executeWithoutResult(tx->{
                jdbc.sql("SELECT id FROM patrol_device WHERE id=:id FOR UPDATE").param("id",deviceId).query(Long.class).single();
                var device=devices.get(deviceId);
                if (!"active".equals(device.status()) || device.lastSeenAt()==null) return;
                var applicable=rules.matching(device);
                if (applicable.isEmpty()) return;
                var type=catalog.type(device.deviceType());
                if (!type.enabled()) return;
                var now=Instant.now();
                long timeout=timeout(device,type);
                for(var rule:applicable) evaluate(rule,device,now,timeout);
            });
        } catch (RuntimeException e) {
            LOG.warn("Alert evaluation failed for device {}", deviceId,e);
        }
    }

    private void evaluate(AlertRules.Rule rule,PatrolDevice device,Instant now,long timeout) {
        var state=jdbc.sql("SELECT * FROM iot_alert_rule_state WHERE rule_id=:rule AND device_id=:device")
                .param("rule",rule.id()).param("device",device.id()).query((rs,n)->new State(instant(rs,"condition_since"),
                        instant(rs,"sample_at"),rs.getObject("sample_value",Double.class),rs.getInt("sample_count"),
                        instant(rs,"last_fired_at"))).optional().orElse(new State(null,null,null,0,null));
        var alert=jdbc.sql("""
                SELECT id,field_id FROM iot_alert WHERE rule_id=:rule AND device_id=:device AND status IN ('active','acknowledged')
                FOR UPDATE
                """).param("rule",rule.id()).param("device",device.id())
                .query((rs,n)->new Open(rs.getLong("id"),rs.getObject("field_id",Long.class))).optional().orElse(null);
        if (alert!=null && !Objects.equals(alert.fieldId(),device.fieldId())) {
            recover(alert,"设备已变更所属地块");
            saveState(rule,device,new State(null,null,null,0,null));
            return;
        }
        var signal=signal(rule,device,now,timeout,state);
        if (signal==null) {
            if (state.since()!=null && state.sampleAt()!=null && !now.isBefore(state.sampleAt().plusSeconds(timeout))) {
                saveState(rule,device,new State(null,state.sampleAt(),state.sampleValue(),0,state.lastFired()));
            }
            return;
        }
        boolean clock=CLOCK_RULES.contains(rule.kind());
        if (!clock && state.sampleAt()!=null && !signal.time().isAfter(state.sampleAt())) return;
        Instant since=signal.breached()?(state.since()==null?signal.time():state.since()):null;
        if (!clock && signal.breached() && state.sampleAt()!=null
                && !signal.time().isBefore(state.sampleAt().plusSeconds(timeout))) since=signal.time();
        Instant fired=state.lastFired();
        if (alert!=null && signal.recovered()) {
            recover(alert,"条件已恢复");
            if ("metric_threshold".equals(rule.kind()) && alert.fieldId()!=null && "real".equals(device.accessMode()))
                events.publishEvent(new AgentAutonomyService.Signal(alert.fieldId(),
                        AgentAutonomyService.EventKind.IOT_RECOVERED,alert.id()));
        } else if (alert!=null && signal.breached()) {
            jdbc.sql("UPDATE iot_alert SET observed_value=:value,last_triggered_at=:time WHERE id=:id")
                    .param("value",signal.value()).param("time",utc(now)).param("id",alert.id()).update();
        } else if (alert==null && since!=null && !signal.time().isBefore(since.plusSeconds(rule.durationSeconds()))
                && (fired==null || !now.isBefore(fired.plusSeconds(rule.cooldownSeconds())))) {
            fire(rule,device,now,signal,since);
            fired=now;
        }
        boolean awaitingFirstReading="data_timeout".equals(rule.kind()) && device.lastTelemetryAt()==null;
        if (clock && !awaitingFirstReading && since==null && state.since()==null && state.lastFired()==null) return;
        Instant sampleAt=awaitingFirstReading?(state.sampleAt()==null?device.lastSeenAt():state.sampleAt()):signal.time();
        saveState(rule,device,new State(since,sampleAt,signal.value(),signal.count(),fired));
    }

    private void recover(Open alert,String note) {
        jdbc.sql("""
                UPDATE iot_alert SET status='resolved',resolved_at=now(),resolved_by='系统',resolution_note=:note
                WHERE id=:id
                """).param("note",note).param("id",alert.id()).update();
        record(alert.id(),"recovered","系统",note,alert.fieldId());
    }

    static long timeout(PatrolDevice device,IotCatalog.DeviceType type) {
        long sample=device.sampleIntervalSeconds()==null?0:3L*device.sampleIntervalSeconds();
        return "simulated".equals(device.accessMode())&&sample>0?sample:Math.max(sample,type.defaultOfflineTimeoutSeconds());
    }

    static Signal signal(AlertRules.Rule rule,PatrolDevice device,Instant now,long timeout,State state) {
        if ("offline".equals(rule.kind())) {
            boolean offline=device.lastStatus().path("iotReportedOnline").isBoolean()
                    && !device.lastStatus().get("iotReportedOnline").booleanValue();
            offline|=!now.isBefore(device.lastSeenAt().plusSeconds(timeout));
            return new Signal(now,null,offline,!offline,0);
        }
        if ("data_timeout".equals(rule.kind())) {
            Instant reference=device.lastTelemetryAt();
            if (reference==null) reference=state.sampleAt()==null?device.lastSeenAt():state.sampleAt();
            boolean stale=!now.isBefore(reference.plusSeconds(rule.threshold()==null?timeout:rule.threshold().longValue()));
            return new Signal(now,(double)Math.max(0,now.getEpochSecond()-reference.getEpochSecond()),stale,!stale,0);
        }
        if ("fault".equals(rule.kind())) {
            boolean fault=device.faultCode()!=null&&!device.faultCode().isBlank();
            return new Signal(now,null,fault,!fault,0);
        }
        var metric=device.latestMetrics().path(rule.metric());
        if (metric.isMissingNode() || metric.isNull()) {
            Double fallback=switch (rule.kind()) {
                case "low_battery" -> device.batteryPct();
                case "low_signal" -> device.signalStrengthPct();
                default -> null;
            };
            Instant observed=device.lastSeenAt();
            return fallback!=null && isFresh(observed,now,timeout)?numeric(rule,observed,fallback):null;
        }
        if (!metric.path("value").isNumber() || !metric.path("timestamp").isTextual()) return null;
        Instant observed=Instant.parse(metric.get("timestamp").textValue());
        if (!isFresh(observed,now,timeout)) return null;
        String quality=metric.path("quality").asText();
        double value=metric.get("value").doubleValue();
        if ("data_anomaly".equals(rule.kind())) {
            boolean anomaly=Set.of("suspect","bad").contains(quality);
            return new Signal(observed,value,anomaly,!anomaly,0);
        }
        if (!"good".equals(quality)) return new Signal(observed,value,false,false,0);
        if ("sensor_stuck".equals(rule.kind())) {
            boolean constant=state.sampleAt()!=null && state.sampleValue()!=null
                    && observed.isBefore(state.sampleAt().plusSeconds(timeout)) && Double.compare(state.sampleValue(),value)==0;
            int count=constant?Math.min(1_000_000,state.count()+1):1;
            return new Signal(observed,value,count>=3,!constant,count);
        }
        return numeric(rule,observed,value);
    }

    private static boolean isFresh(Instant observed,Instant now,long timeout) {
        return observed!=null && !observed.isAfter(now.plusSeconds(5)) && now.isBefore(observed.plusSeconds(timeout));
    }

    static Signal numeric(AlertRules.Rule rule,Instant when,double value) {
        boolean hit=switch(rule.comparison()) {
            case "gt" -> value>rule.threshold();
            case "gte" -> value>=rule.threshold();
            case "lt" -> value<rule.threshold();
            case "lte" -> value<=rule.threshold();
            default -> Double.compare(value,rule.threshold())==0;
        };
        boolean recovered=rule.recovery()==null?!hit
                :rule.comparison().startsWith("g")?value<=rule.recovery():value>=rule.recovery();
        return new Signal(when,value,hit,recovered,0);
    }

    private void fire(AlertRules.Rule rule,PatrolDevice device,Instant now,Signal signal,Instant since) {
        var details=json.createObjectNode().put("conditionSince",since.toString()).put("deviceOnline",device.online())
                .put("deviceName",device.deviceName()).put("deviceSn",device.deviceSn());
        if (device.faultCode()!=null) details.put("faultCode",device.faultCode());
        if (device.faultMessage()!=null) details.put("faultMessage",device.faultMessage());
        details.set("rule",json.valueToTree(rule));
        long id=jdbc.sql("""
                INSERT INTO iot_alert(device_id,field_id,field_label,rule_id,alert_type,source,severity,dedupe_key,title,message,
                    metric_code,observed_value,threshold_value,triggered_at,last_triggered_at,details)
                VALUES (:device,:field,:fieldLabel,:rule,:kind,:source,:severity,:key,:title,:message,:metric,:value,:threshold,
                    :time,:time,CAST(:details AS jsonb)) RETURNING id
                """).param("device",device.id()).param("field",device.fieldId()).param("fieldLabel",device.fieldName())
                .param("rule",rule.id()).param("kind",rule.kind()).param("source",device.accessMode())
                .param("severity",rule.severity()).param("key",rule.id()+":"+device.id()).param("title",rule.name())
                .param("message","检测到设备满足告警条件").param("metric",rule.metric()).param("value",signal.value())
                .param("threshold",rule.threshold()).param("time",utc(now)).param("details",details.toString()).query(Long.class).single();
        record(id,"triggered","系统","规则条件满足",device.fieldId());
        if (device.fieldId()!=null && "real".equals(device.accessMode())) {
            events.publishEvent(new AgentAutonomyService.Signal(device.fieldId(),AgentAutonomyService.EventKind.IOT_ALERT,id));
        }
    }

    private void saveState(AlertRules.Rule rule,PatrolDevice device,State state) {
        jdbc.sql("""
                INSERT INTO iot_alert_rule_state(rule_id,device_id,condition_since,sample_at,sample_value,sample_count,last_fired_at)
                VALUES (:rule,:device,:since,:sample,:value,:count,:fired)
                ON CONFLICT(rule_id,device_id) DO UPDATE SET condition_since=excluded.condition_since,sample_at=excluded.sample_at,
                    sample_value=excluded.sample_value,sample_count=excluded.sample_count,last_fired_at=excluded.last_fired_at
                """).param("rule",rule.id()).param("device",device.id()).param("since",utc(state.since()))
                .param("sample",utc(state.sampleAt())).param("value",state.sampleValue()).param("count",state.count())
                .param("fired",utc(state.lastFired())).update();
    }

    void record(long alertId,String action,String actor,String note,Long fieldId) {
        jdbc.sql("INSERT INTO iot_alert_operation(alert_id,action,actor,note) VALUES (:id,:action,:actor,:note)")
                .param("id",alertId).param("action",action).param("actor",actor).param("note",note).update();
        events.publishEvent(new Changed(alertId,fieldId));
    }

    static Instant instant(ResultSet rs,String col) throws SQLException {
        var timestamp=rs.getObject(col,OffsetDateTime.class);
        return timestamp==null?null:timestamp.toInstant();
    }

    static OffsetDateTime utc(Instant at) { return at==null?null:at.atOffset(ZoneOffset.UTC); }
}
