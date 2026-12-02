package com.peanut.module.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.patrol.PatrolDeviceService;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class TelemetryMqtt {
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(TelemetryMqtt.class);
    private final JdbcClient jdbc;
    private final PatrolDeviceService devices;
    private final IotCatalog catalog;
    private final TelemetryIngestionService ingestion;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    TelemetryMqtt(JdbcClient jdbc,PatrolDeviceService devices,IotCatalog catalog,TelemetryIngestionService ingestion,
            TransactionTemplate transactions,ObjectMapper json) {
        this.jdbc=jdbc;
        this.devices=devices;
        this.catalog=catalog;
        this.ingestion=ingestion;
        this.transactions=transactions;
        this.json=json;
    }

    public com.peanut.module.patrol.PatrolDevice accept(String sn, String kind, JsonNode payload, boolean legacy) {
        var id=jdbc.sql("SELECT id FROM patrol_device WHERE device_sn=:sn").param("sn",sn).query(Long.class).optional();
        try {
            if (id.isEmpty()) throw IotCatalog.bad("设备未登记");
            return transactions.execute(tx -> {
                ingestion.lockDevice(id.get());
                var device=devices.get(id.get());
                if (!payload.isObject() || (payload.has("deviceSn") && !sn.equals(payload.get("deviceSn").asText()))) {
                    throw IotCatalog.bad("遥测设备序列号与主题不匹配");
                }
                if (legacy) {
                    if (!"sensor".equals(device.deviceType()) || !PatrolDeviceService.validSensorReport(payload,device.fieldId())) {
                        throw IotCatalog.bad("旧协议遥测或地块无效");
                    }
                } else if (!authorized(id.get(),payload.path("credential").asText())) {
                    throw IotCatalog.bad("设备凭证无效");
                }
                Boolean online=null;
                var status=json.createObjectNode();
                if ("status".equals(kind)) {
                    if (payload.has("online") && !payload.get("online").isBoolean()) throw IotCatalog.bad("在线状态必须为布尔值");
                    online=payload.path("online").asBoolean(true);
                    copyStatus(payload,status,"faultCode",80);
                    copyStatus(payload,status,"faultMessage",4000);
                }
                boolean stored=ingestion.ingest(id.get(),"real",parse(payload,legacy),online,status);
                if (stored && !legacy) jdbc.sql("UPDATE iot_device_credential SET last_used_at=now() WHERE device_id=:id AND enabled")
                        .param("id",id.get()).update();
                return stored?device:null;
            });
        } catch(ResponseStatusException e) {
            String reason=e.getReason();
            if (e.getStatusCode().is5xxServerError()) {
                LOG.warn("MQTT telemetry write failed for {}: {}",sn,reason);
            } else {
                LOG.debug("Rejected MQTT telemetry for {}: {}",sn,reason);
                var device=id.map(devices::get).orElse(null);
                catalog.event(id.orElse(null),device==null?null:device.fieldId(),"telemetry_rejected",reason,"mqtt",
                        json.createObjectNode().put("deviceSn",sn).put("channel",legacy?"legacy":kind));
            }
            return null;
        }
    }

    private static void copyStatus(JsonNode payload,com.fasterxml.jackson.databind.node.ObjectNode status,String key,int maximum) {
        var value=payload.get(key);
        if (value==null) return;
        if (!value.isNull() && (!value.isTextual() || value.textValue().length()>maximum)) throw IotCatalog.bad("故障字段无效 "+key);
        status.set(key,value);
    }

    boolean authenticate(String username,String clientId,String password) {
        if (username == null || !username.matches("[A-Za-z0-9_-]{1,64}") || password == null
                || !("peanut-device-" + username).equals(clientId)) return false;
        return jdbc.sql("""
                SELECT id FROM patrol_device WHERE device_sn=:sn AND access_mode='real' AND status='active'
                """).param("sn",username).query(Long.class).optional().filter(id -> authorized(id,password)).isPresent();
    }

    private boolean authorized(long id,String credential) {
        if (!credential.matches("[A-Za-z0-9_-]{43}")) return false;
        return jdbc.sql("""
                SELECT secret_hash FROM iot_device_credential WHERE device_id=:id AND enabled
                AND (expires_at IS NULL OR expires_at>now()) ORDER BY id DESC LIMIT 1
                """).param("id",id).query(String.class).optional().map(hash -> matches(hash,credential)).orElse(false);
    }

    private static boolean matches(String hash,String credential) {
        String[] parts=hash.split(":",-1);
        if (parts.length!=4 || !"pbkdf2-sha256".equals(parts[0]) || !"210000".equals(parts[1])) return false;
        var decoder=Base64.getUrlDecoder();
        var spec=new PBEKeySpec(credential.toCharArray(),decoder.decode(parts[2]),210000,256);
        try {
            return MessageDigest.isEqual(decoder.decode(parts[3]),
                    SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot verify MQTT credential",e);
        } finally {
            spec.clearPassword();
        }
    }

    static TelemetryIngestionService.Reading parse(JsonNode payload,boolean legacy) {
        var timeNode=payload.path("timestamp");
        boolean inferred=timeNode.isMissingNode() || timeNode.isNull();
        Instant time;
        try {
            if (inferred) time=Instant.now();
            else if (legacy && timeNode.canConvertToLong() && timeNode.isIntegralNumber()) time=Instant.ofEpochMilli(timeNode.longValue());
            else time=OffsetDateTime.parse(timeNode.asText()).toInstant();
        } catch(DateTimeParseException e) {
            throw IotCatalog.bad("遥测时间格式无效");
        }
        String message=payload.path("messageId").asText();
        if (legacy && message.isBlank()) message=(inferred?UUID.randomUUID():UUID.nameUUIDFromBytes(
                payload.toString().getBytes(StandardCharsets.UTF_8))).toString();
        if (message.isBlank() || message.length()>100 || (!legacy && !payload.path("messageId").isTextual())) {
            throw IotCatalog.bad("messageId 必填且最长 100 字符");
        }
        String boot=null;
        if (payload.has("bootId")) {
            boot=payload.get("bootId").asText();
            if (!payload.get("bootId").isTextual() || boot.isBlank() || boot.length()>80) throw IotCatalog.bad("bootId 无效");
        }
        Long sequence=null;
        if (payload.has("sequence")) {
            var node=payload.get("sequence");
            if (boot==null || !node.isIntegralNumber() || !node.canConvertToLong() || node.asLong()<0) throw IotCatalog.bad("sequence 需要有效的 bootId 和非负整数");
            sequence=node.longValue();
        }
        Map<String,Double> values=new LinkedHashMap<>();
        JsonNode metrics=legacy?payload.path("metrics").isMissingNode()?payload:payload.get("metrics"):payload.path("metrics");
        if (!metrics.isMissingNode() && !metrics.isObject()) throw IotCatalog.bad("metrics 必须为对象");
        if (legacy) {
            TelemetryIngestionService.LEGACY.forEach((key,metric) -> {
                if (metrics.has(key)) values.put(metric,number(metrics.get(key)));
            });
            if (payload.hasNonNull("battery")) values.put("battery_pct",number(payload.get("battery")));
        } else metrics.fields().forEachRemaining(entry -> values.put(entry.getKey(),number(entry.getValue())));
        return new TelemetryIngestionService.Reading(message,boot,sequence,time,inferred,values,
                metadata(payload.path("quality")),metadata(payload.path("units")));
    }

    private static double number(JsonNode node) {
        if (!node.isNumber() || !Double.isFinite(node.doubleValue())) throw IotCatalog.bad("指标必须为有限数值");
        return node.doubleValue();
    }

    private static Map<String,String> metadata(JsonNode node) {
        var result=new LinkedHashMap<String,String>();
        if (node.isMissingNode()) return result;
        if (!node.isObject()) throw IotCatalog.bad("质量或单位必须为对象");
        node.fields().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual()) throw IotCatalog.bad("质量或单位必须为文本");
            result.put(entry.getKey(),entry.getValue().textValue());
        });
        return result;
    }
}
