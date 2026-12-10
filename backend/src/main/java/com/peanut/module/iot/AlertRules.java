package com.peanut.module.iot;

import com.peanut.module.patrol.PatrolDevice;
import com.peanut.module.patrol.PatrolDeviceService;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class AlertRules {
    private static final Set<String> KINDS=Set.of("metric_threshold","offline","low_battery","low_signal",
            "data_timeout","fault","sensor_stuck","data_anomaly");
    private static final Set<String> COMPARISONS=Set.of("gt","gte","lt","lte","eq");
    private static final String COLUMNS="""
            SELECT id,rule_name AS name,scope_type AS scope,device_id,device_type_code AS device_type,
              rule_type AS kind,metric_code AS metric,operator AS comparison,threshold_value AS threshold,
              recovery_value AS recovery,duration_seconds,cooldown_seconds,severity,enabled,source_scope
            FROM iot_threshold_rule
            """;
    record Input(@NotBlank @Size(max=120) String name,@NotBlank String scope,Long deviceId,String deviceType,
            @NotBlank String kind,String metric,String comparison,Double threshold,Double recovery,
            @NotNull @Min(0) @Max(604800) Integer durationSeconds,@NotNull @Min(0) @Max(604800) Integer cooldownSeconds,
            @NotBlank String severity,boolean enabled,String sourceScope) {}
    record Rule(long id,String name,String scope,Long deviceId,String deviceType,String kind,String metric,
            String comparison,Double threshold,Double recovery,int durationSeconds,int cooldownSeconds,
            String severity,boolean enabled,String sourceScope) {}

    private final JdbcClient jdbc;
    private final IotCatalog catalog;
    private final PatrolDeviceService devices;

    AlertRules(JdbcClient jdbc,IotCatalog catalog,PatrolDeviceService devices) {
        this.jdbc=jdbc;
        this.catalog=catalog;
        this.devices=devices;
    }

    List<Rule> list(IotAccess.Actor actor,Long id,String type) {
        PatrolDevice device=id==null?null:devices.get(id);
        if (device!=null) actor.checkField(device.fieldId());
        return jdbc.sql(COLUMNS+" ORDER BY id DESC").query(Rule.class).list().stream()
                .filter(rule -> actor.fields()==null || rule.deviceId()==null
                        || actor.fields().contains(devices.get(rule.deviceId()).fieldId()))
                .filter(rule -> device==null || matches(rule,device))
                .filter(rule -> type==null || rule.scope().equals("global") || type.equals(rule.deviceType())
                        || (rule.deviceId()!=null && type.equals(devices.get(rule.deviceId()).deviceType())))
                .toList();
    }

    List<Rule> matching(PatrolDevice device) {
        return jdbc.sql(COLUMNS+"""
                WHERE enabled AND source_scope=:source AND (scope_type='global' OR (scope_type='device_type' AND device_type_code=:type)
                    OR (scope_type='device' AND device_id=:id)) ORDER BY id FOR SHARE
                """).param("source",device.accessMode()).param("type",device.deviceType()).param("id",device.id()).query(Rule.class).list();
    }

    Rule get(long id) {
        return jdbc.sql(COLUMNS+" WHERE id=:id").param("id",id).query(Rule.class).optional()
                .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"告警规则不存在"));
    }

    Rule validate(Input input,long id) {
        if (!List.of("global","device_type","device").contains(input.scope()) || !KINDS.contains(input.kind())
                || !List.of("info","warning","critical").contains(input.severity())) throw IotCatalog.bad("规则范围、类型或级别无效");
        if (("device".equals(input.scope()))!=(input.deviceId()!=null)
                || ("device_type".equals(input.scope()))!=(input.deviceType()!=null)) throw IotCatalog.bad("请选择生效对象");
        if (input.deviceType()!=null) catalog.type(input.deviceType());
        var device=input.deviceId()==null?null:devices.get(input.deviceId());
        String source=input.sourceScope()==null?"real":input.sourceScope();
        if (!List.of("real","simulated").contains(source)
                || device!=null && !source.equals(device.accessMode())) throw IotCatalog.bad("规则来源须匹配设备接入方式");
        String metric=switch(input.kind()) {
            case "low_battery" -> "battery_pct";
            case "low_signal" -> "signal_strength_pct";
            case "metric_threshold","sensor_stuck","data_anomaly" -> input.metric();
            default -> null;
        };
        boolean numeric=Set.of("low_signal","low_battery","metric_threshold").contains(input.kind());
        String comparison=Set.of("low_battery","low_signal").contains(input.kind())?"lt":input.comparison();
        if (numeric && (comparison==null || !COMPARISONS.contains(comparison) || !finite(input.threshold()))) {
            throw IotCatalog.bad("请输入有效比较条件和阈值");
        }
        if (Set.of("metric_threshold","sensor_stuck","data_anomaly").contains(input.kind()) && metric==null) {
            throw IotCatalog.bad("请选择监测指标");
        }
        if (metric!=null && (device==null?catalog.metrics():catalog.capabilities(device.id())).stream()
                .noneMatch(row->row.enabled() && row.code().equals(metric))) throw IotCatalog.bad("目标设备不支持该指标");
        if (input.recovery()!=null && (!numeric || !finite(input.recovery()) || "eq".equals(comparison)
                || (comparison.startsWith("g") && input.recovery()>=input.threshold())
                || (comparison.startsWith("l") && input.recovery()<=input.threshold()))) {
            throw IotCatalog.bad("恢复阈值须位于触发阈值的另一侧");
        }
        if (Set.of("low_battery","low_signal").contains(input.kind()) && (input.threshold()<0 || input.threshold()>100
                || (input.recovery()!=null && (input.recovery()<0 || input.recovery()>100)))) throw IotCatalog.bad("百分比阈值应在 0 至 100");
        if ("data_timeout".equals(input.kind()) && input.threshold()!=null
                && (!finite(input.threshold()) || input.threshold()<1 || input.threshold()>604800)) throw IotCatalog.bad("超时秒数范围为 1 至 604800");
        return new Rule(id,input.name().strip(),input.scope(),input.deviceId(),input.deviceType(),input.kind(),metric,
                numeric?comparison:null,numeric || "data_timeout".equals(input.kind())?input.threshold():null,input.recovery(),
                input.durationSeconds(),input.cooldownSeconds(),input.severity(),input.enabled(),source);
    }

    @Transactional
    public Rule save(Long id,Input input) {
        if (id!=null) get(id);
        var rule=validate(input,id==null?0:id);
        var sql=id==null?"""
                INSERT INTO iot_threshold_rule(rule_name,scope_type,device_id,device_type_code,rule_type,metric_code,
                  operator,threshold_value,recovery_value,duration_seconds,cooldown_seconds,severity,enabled,source_scope)
                VALUES (:name,:scope,:device,:type,:kind,:metric,:comparison,:threshold,:recovery,:duration,:cooldown,:severity,:enabled,:source)
                RETURNING id
                """:"""
                UPDATE iot_threshold_rule SET rule_name=:name,scope_type=:scope,device_id=:device,device_type_code=:type,
                  rule_type=:kind,metric_code=:metric,operator=:comparison,threshold_value=:threshold,recovery_value=:recovery,
                  duration_seconds=:duration,cooldown_seconds=:cooldown,severity=:severity,enabled=:enabled,source_scope=:source,updated_at=now()
                WHERE id=:id RETURNING id
                """;
        var statement=jdbc.sql(sql).param("name",rule.name()).param("scope",rule.scope()).param("device",rule.deviceId())
                .param("type",rule.deviceType()).param("kind",rule.kind()).param("metric",rule.metric())
                .param("comparison",rule.comparison()).param("threshold",rule.threshold()).param("recovery",rule.recovery())
                .param("duration",rule.durationSeconds()).param("cooldown",rule.cooldownSeconds())
                .param("severity",rule.severity()).param("enabled",rule.enabled()).param("source",rule.sourceScope());
        if (id!=null) statement.param("id",id);
        long saved=statement.query(Long.class).single();
        if (id!=null) resetPending(id);
        return get(saved);
    }

    @Transactional
    public Rule enabled(long id,boolean enabled) {
        get(id);
        jdbc.sql("UPDATE iot_threshold_rule SET enabled=:enabled,updated_at=now() WHERE id=:id")
                .param("enabled",enabled).param("id",id).update();
        resetPending(id);
        return get(id);
    }

    private void resetPending(long id) {
        jdbc.sql("""
                UPDATE iot_alert_rule_state SET condition_since=NULL,sample_at=NULL,sample_value=NULL,sample_count=0
                WHERE rule_id=:id
                """).param("id",id).update();
    }

    static boolean matches(Rule rule,PatrolDevice device) {
        return rule.sourceScope().equals(device.accessMode()) && switch(rule.scope()) {
            case "device" -> rule.deviceId()!=null && rule.deviceId()==device.id();
            case "device_type" -> device.deviceType().equals(rule.deviceType());
            default -> true;
        };
    }

    private static boolean finite(Double value) { return value!=null && Double.isFinite(value); }
}
