package com.peanut.module.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.common.ApiResult;
import com.peanut.module.pest.PestWorkbench;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/iot")
class IotDashboardController {
    private static final ZoneId BEIJING=ZoneId.of("Asia/Shanghai");
    private static final String DEVICES="""
            FROM patrol_device d JOIN iot_device_type t ON d.device_type=t.code
            LEFT JOIN field f ON f.id=d.field_id
            """;
    private static final String FRESHNESS="""
            CASE WHEN d.last_telemetry_at IS NULL THEN 'never'
              WHEN NOT d.online OR d.last_telemetry_at < now()-make_interval(secs=>
                CASE WHEN d.access_mode='simulated' THEN coalesce(d.sample_interval_seconds,60)*3
                  ELSE greatest(coalesce(d.sample_interval_seconds,0)*3,t.default_offline_timeout_seconds) END)
              THEN 'stale' ELSE 'fresh' END
            """;
    private final JdbcClient jdbc;
    private final IotAccess access;
    private final IotCatalog catalog;
    private final IotInflux influx;
    private final PestWorkbench pests;

    record Filter(Long fieldId,String deviceType,String source,Integer hours) {}
    private record Scope(String where,Map<String,Object> params,List<Long> fields) {}
    record Count(String type,String name,long total,long online,long maintenance,long fresh,long stale,long never) {}
    record Metric(String code,String label,String deviceName,long deviceId,String freshness,JsonNode reading,BigDecimal fieldCapacityVwc,Long fieldId) {}
    record Event(long id,Long deviceId,Long fieldId,String kind,String title,String actor,Instant time) {}
    record Alert(long id,long deviceId,Long fieldId,String title,String severity,String source,Instant time) {}
    record Summary(long total,long online,long offline,long maintenance,long activeAlerts,Double onlineRate,long todayPoints,
                   long fresh,long stale,long never,List<Count> types,List<Metric> metrics,List<Alert> alerts,List<Event> events) {}
    record FieldShape(long id,String name,JsonNode geometry) {}
    record Position(long id,String name,String serial,String type,String typeName,Long fieldId,String fieldName,
                    Double longitude,Double latitude,String locationSource,String status,boolean online,
                    String source,String freshness,Instant lastSeenAt,Instant nextMaintenanceAt,int maintenanceIntervalDays) {}
    record MaintenanceDue(long id,String name,Instant dueAt,String source) {}
    record Notifications(List<Alert> alerts,List<MaintenanceDue> maintenance,List<Map<String,Object>> pestAlerts,
                         long alertTotal,long maintenanceTotal,long realAlertTotal,long realMaintenanceTotal) {}
    record NotificationTotals(long total,long real) {}
    record MapData(List<FieldShape> fields,List<Position> devices,boolean truncated) {}

    IotDashboardController(JdbcClient jdbc,IotAccess access,IotCatalog catalog,IotInflux influx,PestWorkbench pests) {
        this.jdbc=jdbc;
        this.access=access;
        this.catalog=catalog;
        this.influx=influx;
        this.pests=pests;
    }

    @GetMapping("/overview")
    ApiResult<Summary> overview(HttpServletRequest request,@ModelAttribute Filter filter) {
        var source=IotAccess.monitoringSource(filter.source());
        var scope=scope(access.actor(request),new Filter(filter.fieldId(),filter.deviceType(),source,filter.hours()));
        var rows=jdbc.sql("""
                SELECT d.device_type,t.name,count(*) AS total,count(*) FILTER(WHERE d.online) AS online,
                    count(*) FILTER(WHERE d.status='maintenance') AS maintenance,
                    count(*) FILTER(WHERE freshness.value='fresh') AS fresh,count(*) FILTER(WHERE freshness.value='stale') AS stale,
                    count(*) FILTER(WHERE freshness.value='never') AS never
                """+DEVICES+" CROSS JOIN LATERAL (SELECT "+FRESHNESS+") freshness(value) "+scope.where()
                +" GROUP BY d.device_type,t.name ORDER BY total DESC,d.device_type").params(scope.params())
                .query((rs,n)->new Count(rs.getString("device_type"),rs.getString("name"),rs.getLong("total"),
                        rs.getLong("online"),rs.getLong("maintenance"),rs.getLong("fresh"),rs.getLong("stale"),rs.getLong("never"))).list();
        long total=rows.stream().mapToLong(Count::total).sum(), online=rows.stream().mapToLong(Count::online).sum();
        var alertFilter=activity(scope,"a");
        if (source!=null) alertFilter=new Scope(alertFilter.where()+" AND a.source=:source ",alertFilter.params(),alertFilter.fields());
        var eventFilter=activity(scope,"e");
        var active=jdbc.sql("SELECT count(*) FROM iot_alert a JOIN patrol_device d ON d.id=a.device_id "+alertFilter.where()
                +" AND a.status IN ('active','acknowledged')").params(alertFilter.params()).query(Long.class).single();
        int hours=filter.hours()==null?24:filter.hours();
        if (!List.of(6,24,168,720).contains(hours)) throw IotCatalog.bad("请选择有效时间范围");
        var since=AlertEngine.utc(Instant.now().minusSeconds(hours*3600L));
        var alerts=jdbc.sql("""
                SELECT a.id,a.device_id,a.field_id,a.title,a.severity,a.source,a.triggered_at
                FROM iot_alert a JOIN patrol_device d ON d.id=a.device_id
                """+alertFilter.where()+" AND a.triggered_at>=:since ORDER BY a.triggered_at DESC,a.id DESC LIMIT 8")
                .params(alertFilter.params()).param("since",since).query((rs,n)->new Alert(rs.getLong("id"),rs.getLong("device_id"),
                        rs.getObject("field_id",Long.class),rs.getString("title"),rs.getString("severity"),rs.getString("source"),
                        AlertEngine.instant(rs,"triggered_at"))).list();
        var events=jdbc.sql("SELECT e.* FROM iot_device_event e JOIN patrol_device d ON d.id=e.device_id "
                +eventFilter.where()+" AND e.created_at>=:since ORDER BY e.created_at DESC,e.id DESC LIMIT 8")
                .params(eventFilter.params()).param("since",since).query(IotDashboardController::event).list();
        var metrics=jdbc.sql("""
                SELECT * FROM (SELECT DISTINCT ON (m.code) m.code,m.display_name,m.display_order,d.device_name,d.id,d.field_id,kv.value,f.field_capacity_vwc,
                """+FRESHNESS.replace("d.last_telemetry_at","(kv.value->>'timestamp')::timestamptz")
                +" AS freshness "+DEVICES+"""
                 CROSS JOIN LATERAL jsonb_each(d.latest_metrics) AS kv(key,value)
                 JOIN iot_metric_definition m ON m.code=kv.key AND m.enabled AND m.category IN ('soil','weather','leaf')
                """+scope.where()+"""
                  AND EXISTS (SELECT 1 FROM iot_device_metric_capability c WHERE c.device_id=d.id AND c.metric_code=m.code AND c.enabled)
                ORDER BY m.code,(d.access_mode='real') DESC,(kv.value->>'timestamp')::timestamptz DESC NULLS LAST,d.id DESC)
                recent ORDER BY display_order LIMIT 10
                """).params(scope.params()).query((rs,n)->new Metric(rs.getString("code"),rs.getString("display_name"),
                        rs.getString("device_name"),rs.getLong("id"),rs.getString("freshness"),catalog.json(rs.getString("value")),
                        rs.getBigDecimal("field_capacity_vwc"),rs.getObject("field_id",Long.class))).list();
        long count=influx.pointCount(LocalDate.now(BEIJING).atStartOfDay(BEIJING).toInstant(),
                filter.deviceType(),source,scope.fields());
        return ApiResult.ok(new Summary(total,online,total-online,rows.stream().mapToLong(Count::maintenance).sum(),active,
                total==0?null:(online*100d)/total,count,rows.stream().mapToLong(Count::fresh).sum(),
                rows.stream().mapToLong(Count::stale).sum(),rows.stream().mapToLong(Count::never).sum(),rows,metrics,alerts,events));
    }

    @GetMapping("/notifications")
    ApiResult<Notifications> notifications(HttpServletRequest request,@RequestParam(required=false) Long fieldId,
            @RequestParam(defaultValue="false") boolean includeSimulated) {
        var source=includeSimulated?null:"real";
        var scope=scope(access.actor(request),new Filter(fieldId,null,source,null));
        var alertScope=activity(scope,"a");
        var alertFrom=" FROM iot_alert a JOIN patrol_device d ON d.id=a.device_id "+alertScope.where()
                +" AND a.status IN ('active','acknowledged') "+(includeSimulated?"":" AND a.source='real' ");
        var maintenanceFrom=scope.where()+"""
                AND d.status IN ('active','maintenance') AND d.maintenance_interval_days>0
                AND d.next_maintenance_at <= now()+interval '7 days'
                """;
        var alerts=jdbc.sql("""
                SELECT a.id,a.device_id,a.field_id,a.title,a.severity,a.source,a.last_triggered_at
                """+alertFrom+"""
                ORDER BY a.last_triggered_at DESC,a.id DESC LIMIT 5
                """).params(alertScope.params()).query((rs,n)->new Alert(rs.getLong("id"),rs.getLong("device_id"),
                        rs.getObject("field_id",Long.class),rs.getString("title"),rs.getString("severity"),
                        rs.getString("source"),AlertEngine.instant(rs,"last_triggered_at"))).list();
        var maintenance=jdbc.sql("""
                SELECT d.id,d.device_name,d.next_maintenance_at,d.access_mode FROM patrol_device d
                """+maintenanceFrom+"""
                ORDER BY d.next_maintenance_at,d.id LIMIT 5
                """).params(scope.params()).query((rs,n)->new MaintenanceDue(rs.getLong("id"),
                        rs.getString("device_name"),AlertEngine.instant(rs,"next_maintenance_at"),rs.getString("access_mode"))).list();
        var alertTotal=jdbc.sql("SELECT count(*) AS total,count(*) FILTER(WHERE a.source='real') AS real "+alertFrom)
                .params(alertScope.params()).query(NotificationTotals.class).single();
        var maintenanceTotal=jdbc.sql("SELECT count(*) AS total,count(*) FILTER(WHERE d.access_mode='real') AS real FROM patrol_device d "
                +maintenanceFrom).params(scope.params()).query(NotificationTotals.class).single();
        var pest=pests.notifications(scope.fields(),includeSimulated);
        return ApiResult.ok(new Notifications(alerts,maintenance,pest.items(),
                alertTotal.total()+pest.total(),maintenanceTotal.total(),
                alertTotal.real()+pest.realTotal(),maintenanceTotal.real()));
    }

    @GetMapping("/devices/map")
    ApiResult<MapData> map(HttpServletRequest request,@ModelAttribute Filter filter) {
        var scope=scope(access.actor(request),new Filter(filter.fieldId(),filter.deviceType(),
                "all".equals(filter.source())?null:filter.source(),filter.hours()));
        var positions=jdbc.sql("""
                SELECT d.id,d.device_sn,d.device_name,d.device_type,t.name AS type_name,d.field_id,f.name AS field_name,
                    d.status,d.online,d.access_mode,d.last_seen_at,d.next_maintenance_at,d.maintenance_interval_days,
                    CASE WHEN d.longitude IS NOT NULL AND d.latitude IS NOT NULL THEN d.longitude
                        ELSE ST_X(position.geom) END AS lng,
                    CASE WHEN d.longitude IS NOT NULL AND d.latitude IS NOT NULL THEN d.latitude
                        ELSE ST_Y(position.geom) END AS lat,
                    CASE WHEN d.longitude IS NOT NULL AND d.latitude IS NOT NULL THEN 'device'
                        WHEN f.id IS NOT NULL THEN 'field' END AS location_source,
                """+FRESHNESS+" AS freshness "+DEVICES+" LEFT JOIN LATERAL ("+FieldDeviceGrid.point("f.geometry", "(d.id % 9)::int", "d.id")
                        +") position ON d.longitude IS NULL OR d.latitude IS NULL "+scope.where()+" ORDER BY d.id LIMIT 501").params(scope.params())
                .query((rs,n)->new Position(rs.getLong("id"),rs.getString("device_name"),rs.getString("device_sn"),
                        rs.getString("device_type"),rs.getString("type_name"),rs.getObject("field_id",Long.class),
                        rs.getString("field_name"),rs.getObject("lng",Double.class),rs.getObject("lat",Double.class),
                        rs.getString("location_source"),rs.getString("status"),rs.getBoolean("online"),
                        rs.getString("access_mode"),rs.getString("freshness"),AlertEngine.instant(rs,"last_seen_at"),
                        AlertEngine.instant(rs,"next_maintenance_at"),rs.getInt("maintenance_interval_days"))).list();
        var ids=new java.util.HashSet<Long>();
        for(var row:positions) if (row.fieldId()!=null) ids.add(row.fieldId());
        if (filter.fieldId()!=null) ids.add(filter.fieldId());
        var fields=ids.isEmpty()?List.<FieldShape>of():jdbc.sql("""
                SELECT id,name,ST_AsGeoJSON(geometry,6) AS shape FROM field WHERE id IN (:ids) ORDER BY id
                """).param("ids",ids).query((rs,n)->new FieldShape(rs.getLong("id"),rs.getString("name"),catalog.json(rs.getString("shape")))).list();
        return ApiResult.ok(new MapData(fields,positions.stream().limit(500).toList(),positions.size()>500));
    }

    private Scope scope(IotAccess.Actor actor,Filter filter) {
        List<Long> fields=actor.fields();
        if (filter.fieldId()!=null) { actor.checkField(filter.fieldId()); fields=List.of(filter.fieldId()); }
        if (filter.source()!=null && !List.of("real","simulated").contains(filter.source())) throw IotCatalog.bad("数据来源无效");
        if (filter.deviceType()!=null) catalog.type(filter.deviceType());
        var where=new StringBuilder(" WHERE d.status <> 'retired' ");
        var params=new LinkedHashMap<String,Object>();
        if (fields!=null) {
            if(fields.isEmpty()) where.append(" AND false ");
            else { where.append(" AND d.field_id IN (:fields) ");params.put("fields",fields); }
        }
        if(filter.deviceType()!=null) {where.append(" AND d.device_type=:type ");params.put("type",filter.deviceType());}
        if(filter.source()!=null) {where.append(" AND d.access_mode=:source ");params.put("source",filter.source());}
        return new Scope(where.toString(),params,fields);
    }

    private Scope activity(Scope scope,String alias) {
        return new Scope(scope.where().replace("d.field_id",alias+".field_id"),scope.params(),scope.fields());
    }

    static Event event(ResultSet rs,int n) throws SQLException {
        return new Event(rs.getLong("id"),rs.getObject("device_id",Long.class),rs.getObject("field_id",Long.class),
                rs.getString("event_type"),rs.getString("summary"),rs.getString("actor"),AlertEngine.instant(rs,"created_at"));
    }
}
