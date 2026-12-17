package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.field.*;
import com.peanut.module.irrigation.IrrigationCommands;
import com.peanut.module.irrigation.IrrigationProtocol;
import com.peanut.module.knowledge.GrowthReportService;
import com.peanut.module.patrol.PatrolService;
import com.peanut.module.pest.PestWorkbench;
import com.peanut.module.prescription.PrescriptionApi;
import com.peanut.module.prescription.PrescriptionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class AgentExecution {
    record Link(String type,List<Long> ids,String deepLink,String memoryHint) {}
    record Event(String eventType,LocalDate eventDate,String productName,String dosageText,BigDecimal totalCostYuan,
                 String remark,Integer safetyIntervalDays) {}
    private final FarmEventService farms;
    private final PrescriptionService prescriptions;
    private final IrrigationCommands irrigation;
    private final JdbcClient db;
    private final ObjectMapper json;
    private final Validator validator;
    private final WatchdogService watchdogs;
    private final FieldMemoryService memories;
    private final PatrolService patrol;
    private final GrowthReportService reports;
    private final PestWorkbench pests;

    AgentExecution(FarmEventService farms,PrescriptionService prescriptions,IrrigationCommands irrigation,
                   JdbcClient db,ObjectMapper json,Validator validator,WatchdogService watchdogs,FieldMemoryService memories,
                   PatrolService patrol,GrowthReportService reports,PestWorkbench pests) {
        this.pests=pests;
        this.patrol=patrol; this.reports=reports;
        this.memories=memories;
        this.watchdogs=watchdogs;
        this.farms=farms; this.prescriptions=prescriptions; this.irrigation=irrigation;
        this.db=db; this.json=json; this.validator=validator;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,message);
    }
    private <T> T validated(T input) {
        var violations=validator.validate(input);
        if (!violations.isEmpty()) throw bad("请核对作业参数："+violations.iterator().next().getPropertyPath());
        return input;
    }

    private <T> T parse(JsonNode input,Class<T> type) {
        if (!input.isObject()) throw bad("作业参数必须是对象");
        try {
            return json.convertValue(input,type);
        } catch (IllegalArgumentException invalid) {
            throw bad("作业参数格式无效");
        }
    }

    Link execute(JsonNode action,JsonNode payload,String actor,HttpServletRequest request) {
        long field=action.required("fieldId").longValue();
        return switch (action.required("actionType").asText()) {
            case "ALERT_RESOLVE" -> handleAlert(field,payload,actor);
            case "PEST_REVIEW" -> {
                long id=target(payload,"detectionId");
                String status=text(payload,"reviewStatus");
                if (!"agreed".equals(status) && !"rejected".equals(status)) throw bad("复核结论无效");
                db.sql("SELECT id FROM pest_detection WHERE id=:id AND field_id=:field AND expert_status='unreviewed' FOR UPDATE")
                        .param("id",id).param("field",field).query(Long.class).optional()
                        .orElseThrow(()->bad("当前地块没有该待复核记录"));
                pests.review(request,id,new PestWorkbench.Review(status,null,"rejected".equals(status)?"none":null,
                        text(payload,"advice"),null));
                yield new Link("PEST_DETECTION",List.of(id),"#/pest?fieldId="+field+"&detectionId="+id,"已完成病虫害复核");
            }
            case "MEMORY_SAVE" -> new Link("FIELD_MEMORY",List.of(memories.create(field,payload,request)),
                    "#/fields?fieldId="+field,"地块记忆已保存，可随时停用");
            case "WATCHDOG_CREATE" -> new Link("WATCHDOG_RULE",List.of(watchdogs.create(payload,request)),
                    "#/fields?fieldId="+field,"哨兵已启用，触发时只会起草待审批单");
            case "FARM_EVENT_BATCH" -> recordEvents(field,payload.path("events"),actor);
            case "IRRIGATION_TASK" -> createTask(field,action,payload,request,null);
            case "PATROL_MISSION" -> createPatrol(field,payload);
            case "GROWTH_REPORT" -> createReport(field,payload);
            case "PRESCRIPTION_DRAFT" -> {
                var data=validated(parse(payload,PrescriptionApi.Create.class));
                var map=prescriptions.create(request,data);
                long mapId=map.required("id").longValue();
                yield new Link("PRESCRIPTION_MAP",List.of(mapId),
                        "#/operations?tab=studio&fieldId="+field+"&prescriptionId="+mapId,null);
            }
            default -> throw bad("不支持的审批动作");
        };
    }

    private static long target(JsonNode payload,String key) {
        var id=payload.path(key);
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue()<1) throw bad("请核对记录编号");
        return id.longValue();
    }

    private Link handleAlert(long field,JsonNode payload,String actor) {
        long id=target(payload,"alertId");
        String action=text(payload,"alertAction"), note=text(payload,"note");
        if (!"acknowledge".equals(action) && !"resolve".equals(action)) throw bad("告警动作无效");
        boolean resolve="resolve".equals(action);
        var update=db.sql(resolve ? """
                UPDATE iot_alert SET status='resolved',resolved_at=now(),resolved_by=:actor,resolution_note=:note
                WHERE id=:id AND field_id=:field AND status IN ('active','acknowledged')
                """ : """
                UPDATE iot_alert SET status='acknowledged',acknowledged_at=now(),acknowledged_by=:actor
                WHERE id=:id AND field_id=:field AND status='active'
                """).param("actor",actor).param("id",id).param("field",field);
        if (resolve) update.param("note",note);
        if (update.update()!=1) throw bad("告警状态已改变或不属于当前地块");
        db.sql("INSERT INTO iot_alert_operation(alert_id,action,actor,note) VALUES (:id,:action,:actor,:note)")
                .param("id",id).param("action",action).param("actor",actor).param("note",note).update();
        return new Link("IOT_ALERT",List.of(id),"#/patrol/analytics?view=alerts&fieldId="+field,"已按你的指令完成告警处置");
    }

    private Link createPatrol(long field,JsonNode payload) {
        var drone=payload.path("droneDeviceId");
        if (!drone.isIntegralNumber() || !drone.canConvertToLong()) throw bad("请选择可用的无人机");
        var dock=payload.path("requiresDock");
        if (!dock.isBoolean()) throw bad("请确认是否需要机库");
        var scheduled=text(payload,"scheduledAt");
        Instant scheduledAt;
        try {
            scheduledAt=scheduled==null?null:Instant.parse(scheduled);
        } catch (DateTimeParseException invalid) {
            throw bad("请核对巡田时间格式");
        }
        var input=validated(new PatrolService.CreateTask(field,text(payload,"taskName"),text(payload,"scheduleCron"),
                scheduledAt,drone.longValue(),null,dock.booleanValue(),payload.get("routeGeojson")));
        var created=patrol.create(input);
        return new Link("PATROL_MISSION",List.of(created.id()),"#/patrol/missions?fieldId="+field,
                payload.path("autoLaunch").asBoolean()?"巡田任务已就绪，尚未起飞，请在巡田中心核对安全条件后下发":
                "已创建无人机巡田任务，可前往巡田中心下发飞行");
    }

    private Link createReport(long field,JsonNode payload) {
        var requested=text(payload,"reportDate");
        if (requested==null) throw bad("请选择报告日期");
        try {
            var report=reports.generate(field,LocalDate.parse(requested));
            return new Link("GROWTH_REPORT",List.of(field),report.pdfUrl(),"PDF 长势报告已生成，点击右侧链接可直接预览或下载");
        } catch (DateTimeParseException invalid) {
            throw bad("报告日期格式无效");
        } catch (IOException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"长势报告生成失败，请稍后重试",failure);
        }
    }

    private static String text(JsonNode payload,String key) {
        var value=payload.path(key);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isTextual()) throw bad("请核对作业参数："+key);
        return value.textValue();
    }

    private Link recordEvents(long field,JsonNode events,String actor) {
        if (!events.isArray() || events.isEmpty()) throw bad("请至少填写一条农事");
        var ids=new ArrayList<Long>();
        int memories=0;
        for (var node:events) {
            var event=parse(node,Event.class);
            if (event.eventType()==null || event.eventDate()==null) throw bad("请填写农事类型和日期");
            FarmEventType type;
            try {
                type=FarmEventType.valueOf(event.eventType().trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException invalid) {
                throw bad("无效的农事类型");
            }
            var cost=event.totalCostYuan();
            if (cost!=null && cost.signum()<0) throw bad("农事费用不能为负");
            var details=Stream.of(event.productName(),event.dosageText())
                    .filter(s->s!=null && !s.isBlank())
                    .filter(s->event.remark()==null || !event.remark().contains(s));
            String remark=String.join(" · ",Stream.concat(details,Stream.ofNullable(event.remark())).toList());
            if (cost!=null && cost.signum()==0) remark="【实付0元】"+remark;
            BigDecimal amount=cost!=null && cost.signum()>0 ? cost : null;
            var input=validated(new FarmEventRequest(type,event.eventDate(),truncate(actor,50),amount,amount==null?null:"元",remark));
            long id=farms.create(field,input).getId();
            ids.add(id);
            if (event.productName()!=null && !event.productName().isBlank() && event.safetyIntervalDays()!=null) {
                int days=event.safetyIntervalDays();
                if (days<1 || days>365) throw bad("请核对产品标签的安全间隔天数");
                var expires=event.eventDate().plusDays(days).atStartOfDay(Agronomy.ZONE).toOffsetDateTime();
                var detail=json.createObjectNode().put("farmEventId",id).put("productName",event.productName())
                        .put("eventDate",event.eventDate().toString()).put("safetyIntervalDays",days);
                db.sql("""
                        INSERT INTO agent_field_memory(field_id,memory_type,title,content,structured_json,source,active,expires_at)
                        VALUES (:field,'PESTICIDE_INTERVAL',:title,:content,CAST(:detail AS jsonb),'AUTO_EVENT',true,:expires)
                        """).param("field",field).param("title",truncate(event.productName(),114)+"安全间隔提醒")
                        .param("content",event.eventDate()+" 使用"+event.productName()+"，暂按 "+days+" 天提醒，请按产品登记标签复核")
                        .param("detail",detail.toString()).param("expires",expires).update();
                memories++;
            }
        }
        return new Link("FARM_EVENT",ids,"#/fields?fieldId="+field,
                memories==0 ? null : "已写入 "+memories+" 条用药安全间隔提醒，实际间隔以产品标签为准");
    }

    private static String truncate(String text,int limit) {
        int end=Math.min(text.length(),limit);
        if (end<text.length() && Character.isHighSurrogate(text.charAt(end-1))) end--;
        return text.substring(0,end);
    }

    Link executeAutomatic(JsonNode action,Runnable safetyCheck) {
        return createTask(action.required("fieldId").longValue(),action,action.required("proposedPayload"),null,
                java.util.Objects.requireNonNull(safetyCheck));
    }

    private Link createTask(long field,JsonNode action,JsonNode p,HttpServletRequest request,Runnable safetyCheck) {
        if (!p.path("deviceId").isIntegralNumber() || !p.path("deviceId").canConvertToLong()) throw bad("请选择在线控制器");
        var original=action.required("proposedPayload");
        var quota=p.path("waterM3PerMu");
        if (!quota.isNumber() || quota.decimalValue().signum()<=0) throw bad("请核对亩均灌水量");
        var water=original.required("treatedAreaMu").decimalValue().multiply(quota.decimalValue())
                .setScale(2,RoundingMode.HALF_UP);
        if (water.signum()<=0) throw bad("总水量四舍五入后必须大于 0.00 m³");
        if (!p.path("totalWaterM3").isNumber() || water.compareTo(p.path("totalWaterM3").decimalValue())!=0)
            throw bad("总水量与亩均灌水量、作业面积不一致");
        var zoneIds=p.path("zoneIds");
        if (!zoneIds.isArray() || zoneIds.isEmpty()) throw bad("请选择至少一个有效阀区");
        for (var zone:zoneIds) {
            if (!zone.isIntegralNumber() || !zone.canConvertToInt()) throw bad("阀区 ID 必须为整数且不能为空");
        }
        var zones=json.convertValue(zoneIds,Integer[].class);
        int duration=p.path("durationMin").asInt();
        var device=p.path("deviceId").longValue();
        var flow=db.sql("SELECT max_flow_lmin FROM irrigation_device WHERE id=:device AND field_id=:field")
                .param("device",device).param("field",field).query(BigDecimal.class).optional()
                .orElseThrow(()->bad("控制器不属于当前地块"));
        if (water.movePointRight(3).compareTo(flow.multiply(BigDecimal.valueOf((long)zones.length*duration)))>0)
            throw bad("用水量超出阀区和时长允许的流量，请分次作业");
        IrrigationProtocol.Fertilizer fertilizer=null;
        if ("fertigation".equals(p.path("mode").asText())) {
            var mass=p.at("/fertilizer/calciumNitrateKg");
            if (!mass.isNumber() || mass.decimalValue().signum()<=0 || !original.at("/fertilizer/calciumNitrateKg").isNumber())
                throw bad("水肥同施需有已确认的补钙处方和有效称料量");
            var concentration=mass.decimalValue().divide(water.movePointRight(1),6,RoundingMode.CEILING);
            if (concentration.compareTo(original.required("maxConcentrationPct").decimalValue())>0)
                throw bad("硝酸钙投料浓度过高，请稀释或分次施用");
            fertilizer=new IrrigationProtocol.Fertilizer(null,null,null,mass.decimalValue().multiply(new BigDecimal("0.26")),concentration);
        }
        var input=validated(new IrrigationCommands.Request(field,device,List.of(zones),"manual",p.path("mode").textValue(),
                duration,water,fertilizer,null,null,p.path("acknowledgeWarnings").asBoolean(),null,"Agri-Agent 审批 "+action.required("id")));
        long task=safetyCheck==null ? irrigation.createApproved(request,input,!"live".equals(action.required("scenarioKey").asText()))
                : irrigation.createAutomatic(input,p.required("maxFlowLMin").decimalValue(),safetyCheck);
        return new Link("IRRIGATION_TASK",List.of(task),"#/operations?tab=irrigation&fieldId="+field,null);
    }
}
