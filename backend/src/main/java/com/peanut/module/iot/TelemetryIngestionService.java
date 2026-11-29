package com.peanut.module.iot;

import java.time.Instant;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.module.patrol.PatrolDevice;
import com.peanut.module.patrol.PatrolDeviceService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.context.ApplicationEventPublisher;

@Service
class TelemetryIngestionService {
    record Sample(UUID bootId, long sequence, Instant time, Map<String,Double> metrics, Map<String,String> quality) {}
    record Reading(String messageId, String bootId, Long sequence, Instant time, boolean inferred,
                   Map<String,Double> metrics, Map<String,String> quality, Map<String,String> units) {}
    static final Map<String,String> LEGACY = Map.of("soil_temp","soil_temp_c","soil_moisture","soil_moisture_legacy_pct",
            "soil_n","soil_n_mg_kg","soil_p","soil_p_mg_kg","soil_k","soil_k_mg_kg");
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final PatrolDeviceService devices;
    private final IotCatalog catalog;
    private final IotInflux influx;
    private final ApplicationEventPublisher events;

    TelemetryIngestionService(JdbcClient jdbc, ObjectMapper json, PatrolDeviceService devices, IotCatalog catalog,
            IotInflux influx, ApplicationEventPublisher events) {
        this.jdbc=jdbc;
        this.json=json;
        this.devices=devices;
        this.catalog=catalog;
        this.influx=influx;
        this.events=events;
    }

    @Transactional
    public boolean ingestSimulated(long id, Sample sample) {
        return ingest(id,"simulated",new Reading(sample.bootId()+":"+sample.sequence(),sample.bootId().toString(),
                sample.sequence(),sample.time(),false,sample.metrics(),sample.quality(),Map.of()),null,json.createObjectNode());
    }

    boolean ingest(long id,String source,Reading sample,Boolean reportedOnline,JsonNode status) {
        lockDevice(id);
        PatrolDevice device=devices.get(id);
        if (!"active".equals(device.status()) || !source.equals(device.accessMode()) || !catalog.type(device.deviceType()).enabled()) {
            throw IotCatalog.bad("设备及类型必须启用且匹配接入来源");
        }
        Instant now=Instant.now();
        var skew=Duration.between(sample.time(),now);
        if (skew.compareTo(Duration.ofDays(31))>0 || skew.compareTo(Duration.ofMinutes(-15))<0) {
            throw IotCatalog.bad("遥测时间超出接收范围");
        }
        var definitions=catalog.capabilities(id);
        var metrics=new LinkedHashMap<>(sample.metrics());
        var quality=new LinkedHashMap<String,String>();
        var latest=json.createObjectNode();
        if ((reportedOnline==null && metrics.isEmpty()) || !metrics.keySet().containsAll(sample.quality().keySet())
                || !metrics.keySet().containsAll(sample.units().keySet())) throw IotCatalog.bad("指标、质量码或单位不匹配");
        for (var entry:metrics.entrySet()) {
            var definition=definitions.stream().filter(metric -> metric.code().equals(entry.getKey())).findFirst()
                    .orElseThrow(() -> IotCatalog.bad("设备不支持指标 " + entry.getKey()));
            double value=entry.getValue();
            String code=sample.quality().getOrDefault(entry.getKey(),"good");
            if (!Double.isFinite(value) || !List.of("good","suspect","bad").contains(code)
                    || (List.of("battery_pct","signal_strength_pct").contains(entry.getKey()) && (value<0 || value>100))) {
                throw IotCatalog.bad("指标值或质量码无效");
            }
            String unit=sample.units().getOrDefault(entry.getKey(),definition.canonicalUnit());
            if (!unit.equals(definition.canonicalUnit())) {
                if ("soil_ec_us_cm".equals(entry.getKey()) && "mS/cm".equals(unit) && "µS/cm".equals(definition.canonicalUnit())) {
                    value*=1000;
                    if (!Double.isFinite(value)) throw IotCatalog.bad("换算结果超出范围");
                    entry.setValue(value);
                } else throw IotCatalog.bad("指标单位无效 " + entry.getKey());
            }
            if ("good".equals(code) && !skew.abs().minusMinutes(5).isNegative()) code="suspect";
            if ("good".equals(code) && ((definition.recommendedMin()!=null && value<definition.recommendedMin())
                    || (definition.recommendedMax()!=null && value>definition.recommendedMax()))) code="suspect";
            quality.put(entry.getKey(),code);
            var old=device.latestMetrics().path(entry.getKey()).path("timestamp");
            if (old.isMissingNode() || !sample.time().isBefore(Instant.parse(old.asText()))) {
                latest.putObject(entry.getKey()).put("value",value).put("unit",definition.canonicalUnit())
                        .put("timestamp",sample.time().toString()).put("source",source).put("quality",code)
                        .put("timestampInferred",sample.inferred());
            }
        }
        var reading=json.createObjectNode().put("timestampInferred",sample.inferred());
        reading.set("metrics",json.valueToTree(metrics));
        reading.set("quality",json.valueToTree(quality));
        if (reportedOnline!=null) reading.put("reportedOnline",reportedOnline);
        if (!status.isEmpty()) reading.set("status",status);
        int inserted=jdbc.sql("""
                INSERT INTO iot_telemetry_dedupe(device_id,message_id,boot_id,sequence_no,sampled_at,field_id,source,reading)
                VALUES (:id,:message,:boot,:sequence,:sampled,:field,:source,CAST(:reading AS jsonb)) ON CONFLICT DO NOTHING
                """).param("id",id).param("message",sample.messageId()).param("boot",sample.bootId())
                .param("sequence",sample.sequence()).param("sampled",sample.time().atOffset(ZoneOffset.UTC))
                .param("field",device.fieldId()).param("source",source).param("reading",reading.toString()).update();
        if (inserted == 0) return false;
        if (sample.sequence()!=null && jdbc.sql("""
                INSERT INTO iot_telemetry_sequence(device_id,boot_id,sequence_no) VALUES (:id,:boot,:sequence)
                ON CONFLICT(device_id,boot_id) DO UPDATE SET sequence_no=excluded.sequence_no
                WHERE excluded.sequence_no>iot_telemetry_sequence.sequence_no
                """).param("id",id).param("boot",sample.bootId()).param("sequence",sample.sequence()).update()==0) {
            throw IotCatalog.bad("同一启动周期内的遥测序号必须递增");
        }
        if (!metrics.isEmpty()) {
            influx.write(id,device.deviceSn(),device.fieldId(),device.deviceType(),source,sample.time(),metrics,quality,sample.inferred());
        }
        if ("real".equals(source) && "sensor".equals(device.deviceType())) {
            influx.writeLegacy(device.deviceSn(),device.fieldId(),sample.time(),metrics);
        }
        jdbc.sql("""
                UPDATE patrol_device SET latest_metrics=latest_metrics||CAST(:latest AS jsonb),
                     last_telemetry_at=greatest(last_telemetry_at,CAST(:time AS timestamptz)),
                     last_seen_at=now(),online=:online,updated_at=now(),
                     last_status=last_status||jsonb_build_object('iotReportedOnline',CAST(:online AS boolean)),
                     fault_code=CASE WHEN :hasFault THEN :fault ELSE fault_code END,
                     fault_message=CASE WHEN :hasMessage THEN :message ELSE fault_message END,
                     battery_pct=coalesce(CAST(:battery AS numeric),battery_pct),
                     signal_strength_pct=coalesce(CAST(:signal AS numeric),signal_strength_pct)
                WHERE id=:id
                """).param("id",id).param("latest",latest.toString()).param("time",metrics.isEmpty()?null:sample.time().atOffset(ZoneOffset.UTC))
                .param("online",!Boolean.FALSE.equals(reportedOnline))
                .param("hasFault",status.has("faultCode")).param("fault",status.path("faultCode").textValue())
                .param("hasMessage",status.has("faultMessage")).param("message",status.path("faultMessage").textValue())
                .param("battery",latest.has("battery_pct")?metrics.get("battery_pct"):null)
                .param("signal",latest.has("signal_strength_pct")?metrics.get("signal_strength_pct"):null).update();
        events.publishEvent(new PatrolDeviceService.StatusChanged(id));
        return true;
    }

    void lockDevice(long id) {
        jdbc.sql("SELECT id FROM patrol_device WHERE id=:id FOR UPDATE").param("id",id).query(Long.class)
                .optional().orElseThrow(() -> IotCatalog.bad("设备不存在"));
    }
}
