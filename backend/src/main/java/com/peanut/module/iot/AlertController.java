package com.peanut.module.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.common.ApiResult;
import com.peanut.module.patrol.PatrolDeviceService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/iot")
class AlertController {
    private static final String READ="SELECT a.*,d.device_name,d.device_sn FROM iot_alert a JOIN patrol_device d ON d.id=a.device_id ";
    private final IotAccess access;
    private final JdbcClient jdbc;
    private final IotCatalog catalog;
    private final AlertRules rules;
    private final AlertEngine engine;
    private final PatrolDeviceService devices;
    private final IotInflux influx;

    record Filter(String status,String severity,Long fieldId,Long deviceId,String kind,String source,String deviceType,
                  Instant start,Instant end,Integer page,Integer size) {}
    record Alert(long id,long deviceId,Long fieldId,String fieldLabel,Long ruleId,String kind,String source,String severity,
                 String status,String title,String message,String metric,Double observed,Double threshold,Instant triggeredAt,
                 Instant lastTriggeredAt,Instant acknowledgedAt,Instant resolvedAt,Instant closedAt,String handler,JsonNode details,
                 String deviceName,String deviceSn) {}
    record Operation(String action,String actor,String note,Instant time) {}
    record Chart(String unit,Instant from,Instant through,List<IotInflux.Row> points) {}
    record Detail(Alert alert,List<Operation> operations,Chart chart) {}
    record Stats(long open,long critical) {}
    record Note(@Size(max=1000) String note) {}
    record Preview(@Valid @NotNull AlertRules.Input rule,long deviceId,Double value) {}
    record Trial(boolean breached,Boolean recovered,Double value,int durationSeconds,String explanation) {}

    AlertController(IotAccess access,JdbcClient jdbc,IotCatalog catalog,AlertRules rules,AlertEngine engine,
            PatrolDeviceService devices,IotInflux influx) {
        this.access=access;
        this.jdbc=jdbc;
        this.catalog=catalog;
        this.rules=rules;
        this.engine=engine;
        this.devices=devices;
        this.influx=influx;
    }

    @GetMapping("/alert-rules")
    ApiResult<List<AlertRules.Rule>> rules(HttpServletRequest request,@RequestParam(required=false) Long deviceId,
            @RequestParam(required=false) String deviceType) {
        return ApiResult.ok(rules.list(access.actor(request),deviceId,deviceType));
    }

    @PostMapping("/alert-rules")
    ApiResult<AlertRules.Rule> add(HttpServletRequest request,@Valid @RequestBody AlertRules.Input input) {
        administrator(request);
        return ApiResult.ok(rules.save(null,input));
    }

    @PutMapping("/alert-rules/{id}")
    ApiResult<AlertRules.Rule> edit(HttpServletRequest request,@PathVariable long id,@Valid @RequestBody AlertRules.Input input) {
        administrator(request);
        return ApiResult.ok(rules.save(id,input));
    }

    @PostMapping("/alert-rules/{id}/{action:enable|disable}")
    ApiResult<AlertRules.Rule> enable(HttpServletRequest request,@PathVariable long id,@PathVariable String action) {
        administrator(request);
        return ApiResult.ok(rules.enabled(id,"enable".equals(action)));
    }

    @PostMapping("/alert-rules/preview")
    ApiResult<Trial> preview(HttpServletRequest request,@Valid @RequestBody Preview input) {
        administrator(request);
        var rule=rules.validate(input.rule(),0);
        var device=devices.get(input.deviceId());
        if (!AlertRules.matches(rule,device)) throw IotCatalog.bad("试算设备不在规则范围内");
        var now=Instant.now();
        var state=new AlertEngine.State(null,null,null,0,null);
        AlertEngine.Signal signal=null;
        if (input.value()!=null) {
            if (!Double.isFinite(input.value()) || rule.comparison()==null) throw IotCatalog.bad("只有数值阈值规则可以试算手填读数");
            signal=AlertEngine.numeric(rule,now,input.value());
        } else if (device.lastSeenAt()!=null) {
            signal=AlertEngine.signal(rule,device,now,AlertEngine.timeout(device,catalog.type(device.deviceType())),state);
        }
        return ApiResult.ok(signal==null?new Trial(false,null,null,rule.durationSeconds(),"暂无可用于试算的数据")
                :new Trial(signal.breached(),signal.recovered(),signal.value(),rule.durationSeconds(),
                        "sensor_stuck".equals(rule.kind())?"卡死规则需要至少三个连续样本":"试算只评估本次条件"));
    }

    @GetMapping("/alerts")
    ApiResult<PageImpl<Alert>> list(HttpServletRequest request,@ModelAttribute Filter filter) {
        var actor=access.actor(request);
        int page=filter.page()==null?0:filter.page(), size=filter.size()==null?20:filter.size();
        if (page<0 || page>100000 || size<1 || size>100) throw IotCatalog.bad("分页范围无效");
        var params=new LinkedHashMap<String,Object>();
        String where=where(actor,filter,params,true);
        long total=jdbc.sql("SELECT count(*) FROM iot_alert a "+where).params(params).query(Long.class).single();
        var rows=jdbc.sql(READ+where+" ORDER BY a.triggered_at DESC,a.id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size",size).param("offset",(long)page*size).query(this::row).list();
        return ApiResult.ok(new PageImpl<>(rows,PageRequest.of(page,size),total));
    }

    @GetMapping("/alerts/stats")
    ApiResult<Stats> stats(HttpServletRequest request,@ModelAttribute Filter filter) {
        var params=new LinkedHashMap<String,Object>();
        String where=where(access.actor(request),filter,params,false);
        return ApiResult.ok(jdbc.sql("""
                SELECT count(*) FILTER(WHERE a.status IN ('active','acknowledged')) AS open,
                       count(*) FILTER(WHERE a.status IN ('active','acknowledged') AND a.severity='critical') AS critical
                FROM iot_alert a
                """+where).params(params).query(Stats.class).single());
    }

    @GetMapping("/alerts/{id}")
    ApiResult<Detail> detail(HttpServletRequest request,@PathVariable long id) {
        var row=checked(access.actor(request),id,false);
        var history=jdbc.sql("SELECT * FROM iot_alert_operation WHERE alert_id=:id ORDER BY id")
                .param("id",id).query((rs,n)->new Operation(rs.getString("action"),rs.getString("actor"),
                        rs.getString("note"),AlertEngine.instant(rs,"operated_at"))).list();
        Chart chart=null;
        if (row.metric()!=null) {
            var from=row.triggeredAt().minus(Duration.ofMinutes(15));
            var to=row.triggeredAt().plus(Duration.ofMinutes(10));
            var metric=catalog.metrics().stream().filter(m->m.code().equals(row.metric())).findFirst().orElseThrow();
            chart=new Chart(metric.canonicalUnit(),from,to,influx.history(List.of(row.deviceId()),row.fieldId(),
                    List.of(row.metric()),row.source(),from,to,null));
        }
        return ApiResult.ok(new Detail(row,history,chart));
    }

    @Transactional
    @PostMapping("/alerts/{id}/{action:acknowledge|resolve|close|note}")
    ApiResult<Alert> action(HttpServletRequest request,@PathVariable long id,@PathVariable String action,
            @Valid @RequestBody(required=false) Note body) {
        var actor=access.actor(request);
        actor.require(IotAccess.Role.OPERATOR);
        var row=checked(actor,id,true);
        String note=body==null||body.note()==null||body.note().isBlank()?null:body.note().strip();
        switch(action) {
            case "acknowledge" -> {
                transition(row,"active");
                jdbc.sql("UPDATE iot_alert SET status='acknowledged',acknowledged_at=now(),acknowledged_by=:actor WHERE id=:id")
                        .param("actor",actor.name()).param("id",id).update();
            }
            case "resolve" -> {
                transition(row,"active","acknowledged");
                jdbc.sql("""
                        UPDATE iot_alert SET status='resolved',resolved_at=now(),resolved_by=:actor,resolution_note=:note WHERE id=:id
                        """).param("actor",actor.name()).param("note",note).param("id",id).update();
            }
            case "close" -> {
                transition(row,"resolved");
                jdbc.sql("UPDATE iot_alert SET status='closed',closed_at=now(),closed_by=:actor WHERE id=:id")
                        .param("actor",actor.name()).param("id",id).update();
            }
            case "note" -> {
                if (note==null) throw IotCatalog.bad("请输入备注");
            }
            default -> throw IotCatalog.bad("处置操作无效");
        }
        engine.record(id,action,actor.name(),note,row.fieldId());
        return ApiResult.ok(checked(actor,id,false));
    }

    private Alert checked(IotAccess.Actor actor,long id,boolean lock) {
        var row=jdbc.sql(READ+" WHERE a.id=:id"+(lock?" FOR UPDATE OF a":"")).param("id",id)
                .query(this::row).optional().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"告警不存在"));
        actor.checkField(row.fieldId());
        return row;
    }

    private String where(IotAccess.Actor actor,Filter filter,Map<String,Object> params,boolean status) {
        var sql=new StringBuilder(" WHERE true ");
        if (filter.fieldId()!=null) actor.checkField(filter.fieldId());
        if (filter.start()!=null && filter.end()!=null && !filter.start().isBefore(filter.end())) throw IotCatalog.bad("开始时间须早于结束时间");
        if (actor.fields()!=null) {
            if (actor.fields().isEmpty()) sql.append(" AND false ");
            else {
                sql.append(" AND a.field_id IN (:fields)");
                params.put("fields",actor.fields());
            }
        }
        condition(sql,params,"field_id","=",filter.fieldId());
        condition(sql,params,"device_id","=",filter.deviceId());
        if (status && "open".equals(filter.status())) sql.append(" AND a.status IN ('active','acknowledged')");
        else if (status) condition(sql,params,"status","=",filter.status());
        condition(sql,params,"severity","=",filter.severity());
        condition(sql,params,"source","=",IotAccess.monitoringSource(filter.source()));
        condition(sql,params,"alert_type","=",filter.kind());
        if(filter.deviceType()!=null) {
            sql.append(" AND EXISTS(SELECT 1 FROM patrol_device d WHERE d.id=a.device_id AND d.device_type=:type)");
            params.put("type",filter.deviceType());
        }
        condition(sql,params,"triggered_at",">=",AlertEngine.utc(filter.start()));
        if (filter.end()!=null) {
            sql.append(" AND a.triggered_at<:end");
            params.put("end",AlertEngine.utc(filter.end()));
        }
        return sql.toString();
    }

    private static void condition(StringBuilder sql,Map<String,Object> params,String col,String op,Object value) {
        if (value==null) return;
        sql.append(" AND a.").append(col).append(op).append(':').append(col);
        params.put(col,value);
    }

    private Alert row(ResultSet rs,int index) throws SQLException {
        var details=catalog.json(rs.getString("details"));
        String handler=rs.getString("closed_by");
        if (handler==null) handler=rs.getString("resolved_by");
        if (handler==null) handler=rs.getString("acknowledged_by");
        return new Alert(rs.getLong("id"),rs.getLong("device_id"),rs.getObject("field_id",Long.class),rs.getString("field_label"),
                rs.getObject("rule_id",Long.class),rs.getString("alert_type"),rs.getString("source"),rs.getString("severity"),
                rs.getString("status"),rs.getString("title"),rs.getString("message"),rs.getString("metric_code"),
                rs.getObject("observed_value",Double.class),rs.getObject("threshold_value",Double.class),
                AlertEngine.instant(rs,"triggered_at"),AlertEngine.instant(rs,"last_triggered_at"),AlertEngine.instant(rs,"acknowledged_at"),
                AlertEngine.instant(rs,"resolved_at"),AlertEngine.instant(rs,"closed_at"),handler,details,
                details.path("deviceName").isTextual()?details.get("deviceName").textValue():rs.getString("device_name"),
                details.path("deviceSn").isTextual()?details.get("deviceSn").textValue():rs.getString("device_sn"));
    }

    private void administrator(HttpServletRequest request) {
        access.actor(request).require(IotAccess.Role.ADMIN);
    }

    private static void transition(Alert alert,String... states) {
        if (!List.of(states).contains(alert.status())) throw new ResponseStatusException(HttpStatus.CONFLICT,"当前告警状态不可执行此操作");
    }
}
