package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.field.FieldEconomicsService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class AgentAutonomyStore {
    private static final String RUN_COLUMNS = """
            SELECT id,field_id AS "fieldId",run_type AS "runType",scenario_key AS "scenarioKey",
              autonomy_mode AS "autonomyMode",status,headline,summary,metrics_json AS metrics,
              action_audit_id AS "actionAuditId",created_at AS "createdAt" FROM agent_daily_run
            """;
    private final JdbcClient db;
    private final AgentRepository repo;

    AgentAutonomyStore(JdbcClient db,AgentRepository repo) {
        this.db=db;
        this.repo=repo;
    }

    boolean lock(long field,boolean immediate) {
        if (immediate) return db.sql("SELECT pg_try_advisory_xact_lock(hashtextextended('agent-autonomy:'||CAST(:f AS text),0))")
                .param("f",field).query(Boolean.class).single();
        return db.sql("SELECT pg_advisory_xact_lock(hashtextextended('agent-autonomy:'||CAST(:f AS text),0))")
                .param("f",field).query((r,n)->true).single();
    }

    AgentAutonomyService.Policy policy(long field) {
        return db.sql("""
                SELECT mode,morning_patrol_enabled,event_trigger_enabled,auto_reflection_enabled,evening_wrap_enabled,
                    max_auto_water_m3_per_mu,max_daily_auto_budget_yuan,
                    morning_patrol_time,evening_wrap_time,event_cooldown_hours,
                    quiet_hours_enabled,quiet_hours_start,quiet_hours_end
                FROM agent_autonomy_policy WHERE field_id=:f
                """).param("f",field).query((r,n)->new AgentAutonomyService.Policy(AgentAutonomyService.Mode.valueOf(r.getString(1)),
                r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getBoolean(5),r.getBigDecimal(6),r.getBigDecimal(7),
                r.getString(8),r.getString(9),r.getInt(10),r.getBoolean(11),r.getString(12),r.getString(13)))
                .optional().orElse(AgentAutonomyService.DEFAULT_POLICY);
    }

    void save(long field,AgentAutonomyService.Policy policy) {
        db.sql("""
                INSERT INTO agent_autonomy_policy(field_id,mode,morning_patrol_enabled,event_trigger_enabled,
                   auto_reflection_enabled,evening_wrap_enabled,max_auto_water_m3_per_mu,max_daily_auto_budget_yuan,
                   morning_patrol_time,evening_wrap_time,event_cooldown_hours,
                   quiet_hours_enabled,quiet_hours_start,quiet_hours_end)
                VALUES (:f,:mode,:morning,:event,:reflection,:evening,:water,:budget,
                   :morningTime,:eveningTime,:cooldown,:quietEnabled,:quietStart,:quietEnd)
                ON CONFLICT(field_id) DO UPDATE SET mode=excluded.mode,morning_patrol_enabled=excluded.morning_patrol_enabled,
                   event_trigger_enabled=excluded.event_trigger_enabled,auto_reflection_enabled=excluded.auto_reflection_enabled,
                   evening_wrap_enabled=excluded.evening_wrap_enabled,max_auto_water_m3_per_mu=excluded.max_auto_water_m3_per_mu,
                   max_daily_auto_budget_yuan=excluded.max_daily_auto_budget_yuan,
                   morning_patrol_time=excluded.morning_patrol_time,evening_wrap_time=excluded.evening_wrap_time,
                   event_cooldown_hours=excluded.event_cooldown_hours,quiet_hours_enabled=excluded.quiet_hours_enabled,
                   quiet_hours_start=excluded.quiet_hours_start,quiet_hours_end=excluded.quiet_hours_end,updated_at=now()
                """).param("f",field).param("mode",policy.mode().name()).param("morning",policy.morningPatrolEnabled())
                .param("event",policy.eventTriggerEnabled()).param("reflection",policy.autoReflectionEnabled())
                .param("evening",policy.eveningWrapEnabled()).param("water",policy.maxAutoWaterM3PerMu())
                .param("budget",policy.maxDailyAutoBudgetYuan())
                .param("morningTime",policy.morningPatrolTime()).param("eveningTime",policy.eveningWrapTime())
                .param("cooldown",policy.eventCooldownHours()).param("quietEnabled",policy.quietHoursEnabled())
                .param("quietStart",policy.quietHoursStart()).param("quietEnd",policy.quietHoursEnd()).update();
    }

    List<Long> fields(List<Long> scope) {
        if (scope!=null && scope.isEmpty()) return List.of();
        var query=db.sql("SELECT id FROM field"+(scope==null?"":" WHERE id IN (:ids)")+" ORDER BY id");
        if (scope!=null) query.param("ids",scope);
        return query.query(Long.class).list();
    }

    boolean hasRun(long field,String scene,String type,OffsetDateTime since) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM agent_daily_run WHERE field_id=:f AND scenario_key=:scene
                    AND run_type=:type AND created_at>=:since)
                """).param("f",field).param("scene",scene).param("type",type).param("since",since).query(Boolean.class).single();
    }

    boolean recentlyHandled(AgentAutonomyService.Signal signal,OffsetDateTime since) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM agent_daily_run WHERE field_id=:f AND scenario_key='live'
                    AND run_type='EVENT_RESPONSE' AND metrics_json->>'eventKind'=:kind
                    AND metrics_json->>'eventSourceId'=:source AND created_at>=:since)
                """).param("f",signal.fieldId()).param("kind",signal.kind().name())
                .param("source",Long.toString(signal.sourceId())).param("since",since).query(Boolean.class).single();
    }

    private static final String REAL_FLIGHTS="""
            FROM patrol_flight p JOIN patrol_device d ON d.id=p.drone_device_id
            WHERE p.field_id=:f AND p.status='done' AND p.ndvi_stats IS NOT NULL
              AND d.access_mode<>'simulated' AND p.raw_image_path NOT LIKE 'demo/%'
            """;

    BigDecimal latestStress(long field,long flight) {
        return db.sql("""
                SELECT (stats->>'red_pct')::numeric FROM (
                    SELECT p.id,p.ndvi_stats AS stats
                """+REAL_FLIGHTS+"""
                    ORDER BY coalesce(p.end_time,p.created_at) DESC,p.id DESC LIMIT 1
                ) latest WHERE id=:id AND jsonb_typeof(stats->'red_pct')='number'
                """).param("f",field).param("id",flight).query(BigDecimal.class).optional().orElse(null);
    }

    boolean needsFlight(long field,OffsetDateTime cutoff) {
        return db.sql("SELECT NOT EXISTS(SELECT 1 "+REAL_FLIGHTS+" AND coalesce(p.end_time,p.created_at)>=:cutoff)")
                .param("f",field).param("cutoff",cutoff).query(Boolean.class).single();
    }

    record PestInfo(String name,String severity,boolean simulated) {}

    PestInfo pestInfo(long field,long detection) {
        return db.sql("""
                SELECT coalesce(expert_pest_name,(
                    SELECT box->>'name' FROM jsonb_array_elements(coalesce(expert_boxes,detections)) box
                    WHERE box->>'name' IS NOT NULL ORDER BY box->'confidence' DESC NULLS LAST LIMIT 1)),severity,is_simulated
                FROM pest_detection WHERE id=:id AND field_id=:f
                    AND expert_status<>'rejected' AND handling_status NOT IN ('treated','ignored')
                """).param("f",field).param("id",detection).query((rs,n)->new PestInfo(rs.getString(1),rs.getString(2),rs.getBoolean(3))).optional().orElse(null);
    }

    List<AgentAutonomyNotifier.Broadcast> broadcasts(List<Long> scope) {
        if (scope!=null && scope.isEmpty()) return List.of();
        var query=db.sql("SELECT to_jsonb(r)::text,f.name FROM ("+RUN_COLUMNS+"""
                 WHERE scenario_key='live' AND status<>'NO_ACTION' AND created_at>=now()-interval '24 hours'
                """+(scope==null?"":" AND field_id IN (:ids)")+
                " ORDER BY created_at DESC,id DESC LIMIT 10) r JOIN field f ON f.id=r.\"fieldId\" ORDER BY r.\"createdAt\" DESC,r.id DESC");
        if (scope!=null) query.param("ids",scope);
        return query.query((rs,n)->AgentAutonomyNotifier.Broadcast.from(repo.parse(rs.getString(1)),rs.getString(2))).list();
    }

    List<Long> waitingForWeather(long field) {
        return db.sql("""
                SELECT p.id FROM agent_daily_run r JOIN prescription_map p
                  ON p.field_id=r.field_id AND p.id::text=r.metrics_json->>'prescriptionId'
                WHERE r.field_id=:f AND r.scenario_key='live' AND r.metrics_json->>'eventKind'='PEST_DETECTION'
                  AND r.metrics_json->>'waitingForWeather'='true' AND p.status='draft'
                  AND NOT EXISTS (SELECT 1 FROM agent_daily_run reminder WHERE reminder.field_id=r.field_id
                      AND reminder.metrics_json->>'eventKind'='SPRAY_WINDOW_READY'
                      AND reminder.metrics_json->>'entityId'=p.id::text)
                ORDER BY p.id
                """).param("f",field).query(Long.class).list();
    }

    boolean flightToday(long field,OffsetDateTime since) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM agent_daily_run WHERE field_id=:f AND scenario_key='live'
                    AND metrics_json->>'eventKind'='ROUTINE_FLIGHT' AND created_at>=:since)
                """).param("f",field).param("since",since).query(Boolean.class).single();
    }

    record AlertInfo(String kind,String metric,String title,long deviceId,String status,boolean recovered) {
        boolean hardware() {
            return java.util.Set.of("offline","low_battery","fault","sensor_stuck").contains(kind);
        }
    }

    AlertInfo alertInfo(long field,long id) {
        return db.sql("""
                SELECT a.alert_type,a.metric_code,a.title,a.device_id,a.status,
                  a.alert_type='metric_threshold' AND d.online AND d.status='active' AND m->>'quality'='good'
                  AND (m->>'timestamp')::timestamptz BETWEEN greatest(a.last_triggered_at,now()-interval '5 minutes') AND now()
                  AND jsonb_typeof(m->'value')='number' AND CASE a.details->'rule'->>'comparison'
                    WHEN 'lt' THEN v>=a.threshold_value AND v>=coalesce(recovery,a.threshold_value)
                    WHEN 'lte' THEN v>a.threshold_value AND v>=coalesce(recovery,a.threshold_value)
                    WHEN 'gt' THEN v<=a.threshold_value AND v<=coalesce(recovery,a.threshold_value)
                    WHEN 'gte' THEN v<a.threshold_value AND v<=coalesce(recovery,a.threshold_value)
                    ELSE false END
                FROM iot_alert a JOIN patrol_device d ON d.id=a.device_id AND d.field_id=a.field_id
                CROSS JOIN LATERAL (SELECT d.latest_metrics->a.metric_code AS m) sample
                CROSS JOIN LATERAL (SELECT (m->>'value')::float8 AS v,(a.details->'rule'->>'recovery')::float8 AS recovery) limits
                WHERE a.field_id=:f AND a.id=:id AND a.source='real' AND d.access_mode='real' AND a.status='active'
                FOR UPDATE OF a,d
                """).param("f",field).param("id",id).query((rs,n)->new AlertInfo(rs.getString(1),rs.getString(2),
                    rs.getString(3),rs.getLong(4),rs.getString(5),rs.getBoolean(6))).optional().orElse(null);
    }

    // alertInfo locks the device, serializing maintenance requests for concurrent alerts.
    long maintenance(AlertInfo alert) {
        String type=switch(alert.kind()) {
            case "low_battery" -> "battery";
            case "sensor_stuck" -> "calibration";
            case "fault" -> "repair";
            default -> "inspection";
        };
        var existing=db.sql("""
                SELECT id FROM patrol_device_maintenance WHERE device_id=:device AND maintenance_type=:type
                    AND status IN ('planned','in_progress') ORDER BY id LIMIT 1
                """).param("device",alert.deviceId()).param("type",type).query(Long.class).optional();
        return existing.orElseGet(()->db.sql("""
                INSERT INTO patrol_device_maintenance(device_id,maintenance_type,status,description,operator_name)
                VALUES (:device,:type,'planned',:title,'agri-agent-autonomy') RETURNING id
                """).param("device",alert.deviceId()).param("type",type).param("title",alert.title()).query(Long.class).single());
    }

    void handleAlert(long field,long id,boolean resolve,String note) {
        var sql=db.sql(resolve?"""
                UPDATE iot_alert SET status='resolved',resolved_at=now(),resolved_by='agri-agent-autonomy',resolution_note=:note
                WHERE id=:id AND field_id=:f AND status='active' AND source='real'
                """:"""
                UPDATE iot_alert SET status='acknowledged',acknowledged_at=now(),acknowledged_by='agri-agent-autonomy'
                WHERE id=:id AND field_id=:f AND status='active' AND source='real'
                """).param("f",field).param("id",id);
        if (resolve) sql.param("note",note);
        if (sql.update()==1) db.sql("""
                INSERT INTO iot_alert_operation(alert_id,action,actor,note) VALUES (:id,:action,'agri-agent-autonomy',:note)
                """).param("id",id).param("action",resolve?"resolve":"acknowledge").param("note",note).update();
    }

    enum Alert { DRY, OTHER, INACTIVE }

    Alert alert(long field,long id) {
        return db.sql("""
                SELECT alert_type='metric_threshold' AND metric_code='soil_moisture_vwc_pct'
                    AND details->'rule'->>'comparison' IN ('lt','lte') AND observed_value<=threshold_value
                    AND severity<>'critical'
                FROM iot_alert WHERE id=:id AND field_id=:f AND source='real' AND status='active'
                """).param("f",field).param("id",id).query((r,n)->r.getBoolean(1)?Alert.DRY:Alert.OTHER)
                .optional().orElse(Alert.INACTIVE);
    }

    boolean duplicateDraft(long field,AgentProposals.Card card,OffsetDateTime since) {
        var p=card.proposedPayload();
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM agent_action_audit WHERE field_id=:f AND scenario_key='live'
                    AND action_type=:type AND (created_at>=:since OR status='PENDING')
                    AND coalesce(proposed_payload_json->>'mapType','')=:mapType
                    AND coalesce(proposed_payload_json->>'targetPestCode','')=:pest
                    AND coalesce(proposed_payload_json->>'alertId','')=:alert)
                """).param("f",field).param("type",card.actionType()).param("since",since)
                .param("mapType",p.path("mapType").asText("")).param("pest",p.path("targetPestCode").asText(""))
                .param("alert",p.path("alertId").asText("")).query(Boolean.class).single();
    }

    int recentPests(long field,OffsetDateTime since) {
        return db.sql("""
                SELECT count(*) FROM pest_detection WHERE field_id=:f AND created_at>=:since
                    AND NOT is_simulated AND severity<>'none' AND expert_status<>'rejected'
                """).param("f",field).param("since",since).query(Integer.class).single();
    }

    record PendingPests(int count,int realCount,String latestName) {}

    PendingPests pendingPests(long field) {
        return db.sql("""
                SELECT count(*)::int,
                       count(*) FILTER (WHERE NOT is_simulated)::int,
                       (SELECT coalesce(nullif(btrim(expert_pest_name),''),
                           nullif(btrim(expert_boxes->0->>'name'),''),
                           nullif(btrim(detections->0->>'name'),''))
                        FROM pest_detection p2
                        WHERE p2.field_id=:f AND p2.handling_status IN ('pending','confirmed')
                          AND p2.expert_status<>'rejected'
                          AND jsonb_array_length(coalesce(p2.expert_boxes,
                              CASE WHEN jsonb_typeof(p2.detections)='array' THEN p2.detections ELSE '[]'::jsonb END))>0
                        ORDER BY p2.created_at DESC, p2.id DESC LIMIT 1)
                FROM pest_detection
                WHERE field_id=:f AND handling_status IN ('pending','confirmed')
                  AND expert_status<>'rejected'
                  AND jsonb_array_length(coalesce(expert_boxes,
                      CASE WHEN jsonb_typeof(detections)='array' THEN detections ELSE '[]'::jsonb END))>0
                """).param("f",field).query((rs,n)->new PendingPests(rs.getInt(1),rs.getInt(2),rs.getString(3))).single();
    }

    boolean hasAction(long field,String scene,String type,OffsetDateTime since,OffsetDateTime until) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM agent_action_audit WHERE field_id=:f AND scenario_key=:scene AND action_type=:type
                    AND created_at>=:since AND created_at<:until)
                """).param("f",field).param("scene",scene).param("type",type).param("since",since).param("until",until)
                .query(Boolean.class).single();
    }

    long record(long field,String scene,AgentAutonomyService.Mode mode,String type,String status,
                String headline,String summary,JsonNode metrics,Long action) {
        return db.sql("""
                INSERT INTO agent_daily_run(field_id,run_type,scenario_key,autonomy_mode,status,headline,summary,metrics_json,action_audit_id)
                VALUES (:f,:type,:scene,:mode,:status,:headline,:summary,CAST(:metrics AS jsonb),:action) RETURNING id
                """).param("f",field).param("type",type).param("scene",scene).param("mode",mode.name())
                .param("status",status).param("headline",headline).param("summary",summary)
                .param("metrics",metrics.toString()).param("action",action).query(Long.class).single();
    }

    JsonNode run(long id) {
        return db.sql("SELECT to_jsonb(r)::text FROM ("+RUN_COLUMNS+" WHERE id=:id) r").param("id",id)
                .query((r,n)->repo.parse(r.getString(1))).single();
    }

    List<JsonNode> recent(long field,String scene) {
        return db.sql("SELECT to_jsonb(r)::text FROM ("+RUN_COLUMNS+
                " WHERE field_id=:f AND scenario_key=:scene ORDER BY created_at DESC,id DESC LIMIT 20) r")
                .param("f",field).param("scene",scene).query((r,n)->repo.parse(r.getString(1))).list();
    }

    List<JsonNode> pending(long field,String scene,List<Long> ids) {
        if (ids!=null && ids.isEmpty()) return List.of();
        var query=db.sql("SELECT to_jsonb(a)::text FROM (SELECT "+AgentRepository.ACTION_COLUMNS+
                " FROM agent_action_audit WHERE field_id=:f AND scenario_key=:scene AND status='PENDING'"+
                (ids==null?"":" AND id IN (:ids)")+" ORDER BY id DESC) a").param("f",field).param("scene",scene);
        if (ids!=null) query.param("ids",ids);
        return query.query((r,n)->repo.parse(r.getString(1))).list();
    }

    Map<String,Object> counts(long field,String scene,OffsetDateTime since) {
        return db.sql("""
                SELECT count(*) FILTER (WHERE status IN ('COMPLETED','AUTO_EXECUTED','NO_ACTION')) AS "autoCompleted",
                    count(*) FILTER (WHERE scenario_key='live' AND metrics_json->>'manual' IS DISTINCT FROM 'true'
                        AND (status='AUTO_EXECUTED' OR (status='COMPLETED' AND action_audit_id IS NULL)
                            OR (status='NO_ACTION' AND run_type='MORNING_PATROL' AND metrics_json->>'inspectionDone'='true')))
                        AS "autoDoneToday",
                    count(*) FILTER (WHERE status='VETOED') AS "vetoed",
                    count(DISTINCT action_audit_id) FILTER (WHERE EXISTS
                        (SELECT 1 FROM agent_action_audit a WHERE a.id=r.action_audit_id AND a.status='PENDING'))
                    + count(*) FILTER (WHERE EXISTS (SELECT 1 FROM agent_action_audit m
                        WHERE m.id=(r.metrics_json->>'patrolActionId')::bigint AND m.status='PENDING')) AS "pendingApproval"
                FROM agent_daily_run r WHERE field_id=:f AND scenario_key=:scene AND created_at>=:since
                """).param("f",field).param("scene",scene).param("since",since).query().singleRow();
    }

    JsonNode latestWindow(long field,String scene) {
        return db.sql("""
                SELECT (metrics_json->'tomorrowWindow')::text FROM agent_daily_run
                WHERE field_id=:f AND scenario_key=:scene AND run_type='EVENING_WRAP' AND jsonb_exists(metrics_json,'tomorrowWindow')
                ORDER BY created_at DESC,id DESC LIMIT 1
                """)
                .param("f",field).param("scene",scene).query((r,n)->repo.parse(r.getString(1))).optional()
                .orElse(com.fasterxml.jackson.databind.node.NullNode.instance);
    }

    BigDecimal charged(long field,long exclude,OffsetDateTime since) {
        return db.sql("""
                SELECT coalesce(sum((metrics_json->>'autoCostYuan')::numeric),0) FROM agent_daily_run
                WHERE field_id=:f AND scenario_key='live' AND id<>:id AND created_at>=:since
                """).param("f",field).param("id",exclude).param("since",since).query(BigDecimal.class).single();
    }

    void annotate(long id,String status,String headline,String summary,ObjectNode details) {
        db.sql("""
                UPDATE agent_daily_run SET status=:status,headline=:headline,summary=:summary,
                metrics_json=coalesce(metrics_json,'{}'::jsonb)||CAST(:details AS jsonb) WHERE id=:id
                """).param("id",id).param("status",status).param("headline",headline).param("summary",summary)
                .param("details",details.toString()).update();
    }

    boolean safetyInterval(long field) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM agent_field_memory WHERE field_id=:f AND active
                    AND memory_type='PESTICIDE_INTERVAL' AND (expires_at IS NULL OR expires_at>now()))
                """).param("f",field).query(Boolean.class).single();
    }

    boolean unacknowledgedWarning(long field,long dryAlert) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM iot_alert WHERE field_id=:f AND source='real' AND status='active'
                    AND severity IN ('warning','critical') AND (id<>:dry OR severity='critical'))
                """).param("f",field).param("dry",dryAlert).query(Boolean.class).single();
    }

    boolean online(long field,long device) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM irrigation_device WHERE id=:id AND field_id=:f AND online
                    AND status='active' AND access_mode<>'simulated' AND current_phase IS DISTINCT FROM 'fault')
                """).param("id",device).param("f",field).query(Boolean.class).single();
    }

    BigDecimal estimatedWaterCost(long field,BigDecimal water) {
        var price=db.sql("SELECT water_yuan_per_m3 FROM field_economics_profile WHERE field_id=:f")
                .param("f",field).query(BigDecimal.class).optional().orElseGet(FieldEconomicsService::defaultWaterYuanPerM3);
        return price.multiply(water).setScale(2,RoundingMode.CEILING);
    }

    String restoreRejectedDispatch(long action,long task) {
        return db.sql("""
                UPDATE agent_action_audit a SET status='PENDING',final_payload_json=NULL,operator_name=NULL,
                    decided_at=NULL,executed_at=NULL,linked_entity_type=NULL,linked_entity_id=NULL,reflection_json=NULL
                FROM irrigation_task t WHERE a.id=:action AND a.linked_entity_id=t.id AND t.id=:task
                    AND a.status='EXECUTED' AND a.operator_name='agri-agent-autonomy' AND t.status='failed'
                    AND EXISTS (SELECT 1 FROM irrigation_event_log WHERE task_id=t.id AND event_type='command_rejected')
                    AND NOT EXISTS (SELECT 1 FROM irrigation_event_log WHERE task_id=t.id AND event_type='command_start')
                RETURNING t.failure_reason
                """).param("action",action).param("task",task).query(String.class).optional().orElse(null);
    }

    boolean startAcknowledged(long task) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM irrigation_event_log WHERE task_id=:id AND event_type='command_start'
                    AND payload->>'acknowledged'='true')
                """).param("id",task).query(Boolean.class).single();
    }

    JsonNode totals(long field,LocalDate day,OffsetDateTime since,OffsetDateTime until) {
        return db.sql("""
                SELECT jsonb_build_object(
                 'farmEventCount',(SELECT count(*) FROM farm_event f WHERE f.field_id=:f AND event_date=:day
                        AND coalesce(remark,'') NOT LIKE '【计划】%' AND coalesce(remark,'') NOT LIKE '【模拟%'),
                 'irrigationCompleted',count(*),'reportedWaterTaskCount',count(actual_water_m3),
                 'actualWaterM3',sum(actual_water_m3))::text
                FROM irrigation_task WHERE field_id=:f AND status='done' AND NOT is_simulated
                  AND finished_at>=:since AND finished_at<:until
                """).param("f",field).param("day",day).param("since",since).param("until",until)
                .query((r,n)->repo.parse(r.getString(1))).single();
    }
}
