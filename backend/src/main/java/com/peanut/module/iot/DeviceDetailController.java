package com.peanut.module.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.common.ApiResult;
import com.peanut.module.patrol.PatrolDevice;
import com.peanut.module.patrol.PatrolDeviceService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/iot/devices/{id}")
class DeviceDetailController {
    private final IotAccess access;
    private final PatrolDeviceService devices;
    private final IotCatalog catalog;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    record Group(long id,String name) {}
    record Work(long active,long overdue) {}
    record Detail(JsonNode device,List<IotCatalog.Metric> capabilities,List<Group> groups,
                  IotDashboardController.FieldShape field,Long activeAlerts,Work maintenance,boolean credentialsConfigured) {}
    record Raw(String messageId,String bootId,Long sequence,Long fieldId,String source,Instant timestamp,Instant receivedAt,JsonNode reading) {}
    record Audit(IotDashboardController.Event event,JsonNode context) {}

    DeviceDetailController(IotAccess access,PatrolDeviceService devices,IotCatalog catalog,JdbcClient jdbc,ObjectMapper json) {
        this.access=access;this.devices=devices;this.catalog=catalog;this.jdbc=jdbc;this.json=json;
    }

    @GetMapping("/detail")
    ApiResult<Detail> detail(HttpServletRequest request,@PathVariable long id) {
        var actor=access.actor(request);
        var device=authorized(id,actor);
        var groups=jdbc.sql("""
                SELECT g.id,g.group_name AS name FROM iot_device_group g JOIN iot_device_group_member m ON m.group_id=g.id
                WHERE m.device_id=:id ORDER BY g.group_name
                """).param("id",id).query(Group.class).list();
        var field=device.fieldId()==null?null:jdbc.sql("SELECT id,name,ST_AsGeoJSON(geometry,6) shape FROM field WHERE id=:id")
                .param("id",device.fieldId()).query((rs,n)->new IotDashboardController.FieldShape(rs.getLong("id"),
                        rs.getString("name"),catalog.json(rs.getString("shape")))).single();
        var filter=params(id,actor);
        var active=jdbc.sql("SELECT count(*) FROM iot_alert WHERE device_id=:id AND status IN ('active','acknowledged')"
                +scope(actor)).params(filter).query(Long.class).single();
        var work=jdbc.sql("""
                SELECT count(*) active,count(*) FILTER(WHERE due_at<now()) overdue FROM patrol_device_maintenance
                WHERE device_id=:id AND status IN ('planned','in_progress')
                """).param("id",id).query(Work.class).single();
        var credential=jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM iot_device_credential WHERE device_id=:id AND enabled
                        AND (expires_at IS NULL OR expires_at>now()))
                """).param("id",id).query(Boolean.class).single();
        ObjectNode data=json.valueToTree(device);
        data.set("lastStatus",redact(data.get("lastStatus")));
        data.set("capabilities",redact(data.get("capabilities")));
        if (actor.fields()!=null && device.parentDeviceId()!=null
                && !actor.fields().contains(devices.get(device.parentDeviceId()).fieldId())) {
            data.remove(List.of("parentDeviceId","parentDeviceName","parentDeviceSn","parentOnline"));
        }
        return ApiResult.ok(new Detail(data,catalog.capabilities(id),groups,field,active,work,credential));
    }

    @GetMapping("/telemetry/raw")
    ApiResult<PageImpl<Raw>> raw(HttpServletRequest request,@PathVariable long id,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size) {
        var actor=access.actor(request);
        authorized(id,actor);
        var paging=page(page,size);
        var query=" FROM iot_telemetry_dedupe WHERE device_id=:id AND sampled_at IS NOT NULL"+scope(actor);
        var params=params(id,actor);
        long total=jdbc.sql("SELECT count(*)"+query).params(params).query(Long.class).single();
        var rows=jdbc.sql("SELECT *"+query+" ORDER BY sampled_at DESC,id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size",size).param("offset",paging.getOffset())
                .query((rs,n)->new Raw(rs.getString("message_id"),rs.getString("boot_id"),rs.getObject("sequence_no",Long.class),
                        rs.getObject("field_id",Long.class),rs.getString("source"),AlertEngine.instant(rs,"sampled_at"),
                        AlertEngine.instant(rs,"received_at"),redact(catalog.json(rs.getString("reading"))))).list();
        return ApiResult.ok(new PageImpl<>(rows,paging,total));
    }

    @GetMapping("/events")
    ApiResult<PageImpl<Audit>> events(HttpServletRequest request,@PathVariable long id,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size) {
        var actor=access.actor(request);
        authorized(id,actor);
        var paging=page(page,size);
        var query=" FROM iot_device_event WHERE device_id=:id"+scope(actor);
        var params=params(id,actor);
        long total=jdbc.sql("SELECT count(*)"+query).params(params).query(Long.class).single();
        var rows=jdbc.sql("SELECT *"+query+" ORDER BY created_at DESC,id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size",size).param("offset",paging.getOffset())
                .query((rs,n)->new Audit(IotDashboardController.event(rs,n),redact(catalog.json(rs.getString("payload"))))).list();
        return ApiResult.ok(new PageImpl<>(rows,paging,total));
    }

    private PatrolDevice authorized(long id,IotAccess.Actor actor) {
        var device=devices.get(id);
        actor.checkField(device.fieldId());
        return device;
    }

    private static PageRequest page(int page,int size) {
        if (page<0 || page>10000 || size<1 || size>100) throw IotCatalog.bad("分页范围无效");
        return PageRequest.of(page,size);
    }

    private static String scope(IotAccess.Actor actor) { return actor.fields()==null?"":" AND field_id IN (:fields)"; }

    private static Map<String,Object> params(long id,IotAccess.Actor actor) {
        var params=new LinkedHashMap<String,Object>();
        params.put("id",id);
        if(actor.fields()!=null) params.put("fields",actor.fields());
        return params;
    }

    private JsonNode redact(JsonNode node) {
        return redact(json,node);
    }

    static JsonNode redact(ObjectMapper json,JsonNode node) {
        if (node.isObject()) {
            var copy=json.createObjectNode();
            node.fields().forEachRemaining(entry->{
                String key=entry.getKey().toLowerCase(Locale.ROOT);
                if(key.matches(".*(password|secret|token|credential|authorization|api_?key|private_?key).*")) {
                    copy.put(entry.getKey(),"••••");
                } else copy.set(entry.getKey(),redact(json,entry.getValue()));
            });
            return copy;
        }
        if (node.isArray()) {
            var copy=json.createArrayNode();
            node.forEach(value->copy.add(redact(json,value)));
            return copy;
        }
        return node;
    }
}
