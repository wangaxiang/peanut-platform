package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.field.FieldVO;
import com.peanut.module.irrigation.IrrigationContext;
import com.peanut.module.prescription.PrescriptionService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class AgentProposals {
    record Card(long id,long fieldId,String actionType,String safetyLevel,String status,String vetoReason,
                JsonNode proposedPayload) {}
    record Pin(long fieldId,String fieldName,int priority,String status,String label) {}
    record Spatial(Long flyToFieldId,String fieldName,String focusReason,String switchLayer,String highlightLabel,List<Pin> priorityPins) {}

    private final JdbcClient db;
    private final ObjectMapper json;
    private final PrescriptionService prescriptions;
    private final FieldMemoryService memories;
    AgentProposals(JdbcClient db,ObjectMapper json,PrescriptionService prescriptions,FieldMemoryService memories) {
        this.memories=memories;
        this.db=db; this.json=json; this.prescriptions=prescriptions;
    }

    Spatial spatial(FieldVO field,JsonNode intent) {
        String layer=intent.path("requestedLayer").textValue();
        String label=switch (String.valueOf(layer)) {
            case "ndvi" -> "NDVI 长势";
            case "prescription" -> "变量处方";
            case "pest" -> "病虫害";
            default -> field.name();
        };
        return new Spatial(field.id(),field.name(),intent.path("spatialRequested").asBoolean()
                ? "按用户要求定位地块" : "本轮决策地块",layer,label,List.of());
    }

    private Card card(String type,ObjectNode payload,String reason) {
        // Reserve the public SSE id. The row and its turn commit together after stream verification.
        long id=db.sql("SELECT nextval(pg_get_serial_sequence('agent_action_audit','id'))").query(Long.class).single();
        return new Card(id,payload.required("fieldId").longValue(),type,
                reason!=null || type.equals("IRRIGATION_TASK") ? "L3" : "L2",
                reason==null ? "PENDING" : "VETOED_BLOCKED",reason,payload);
    }

    Card batch(long field,JsonNode events) {
        return card("FARM_EVENT_BATCH",json.createObjectNode().put("fieldId",field).set("events",events),null);
    }

    Card memory(long field,JsonNode intent) {
        return card("MEMORY_SAVE",json.createObjectNode().put("fieldId",field)
                .put("memoryType",intent.required("memoryType").asText())
                .put("title",intent.required("memoryTitle").asText())
                .put("content",intent.required("memoryContent").asText()),null);
    }

    Card watchdog(long field,String message,JsonNode parsed) {
        ObjectNode payload=parsed.deepCopy();
        return card("WATCHDOG_CREATE",payload.put("fieldId",field).put("naturalText",message),null);
    }

    Card watchdogAction(FieldVO field,JsonNode rule,OperationsAgent operations,boolean demo,LocalDate today) {
        var label=rule.required("proposedActionLabel").asText();
        return switch (rule.required("proposedActionType").asText()) {
            case "IRRIGATION_TASK" -> {
                if (field.areaMu()==null || field.areaMu().signum()<=0)
                    yield schedule(field.id(),today,"INSPECT","核实地块面积后复核灌溉条件");
                var mode=AgentStrategyMode.BALANCED;
                var preview=operations.preview(field,mode,"IRRIGATION_AND_CALCIUM",BigDecimal.ONE,label,
                        operations.devices(field.id()),null);
                yield task(field,preview,demo,mode);
            }
            case "PRESCRIPTION_DRAFT" -> draft(field,label.contains("植保"));
            case "FARM_EVENT_BATCH" -> schedule(field.id(),today,label.contains("抢收")?"HARVEST":
                    label.contains("排涝")?"DRAIN":"INSPECT",label);
            default -> throw new IllegalArgumentException("不支持的哨兵动作");
        };
    }

    Card schedule(long field,LocalDate today,String type,String detail) {
        var event=json.createObjectNode().put("eventType",type).put("eventDate",today.toString())
                .put("remark","【计划】"+detail).putNull("productName").putNull("dosageText")
                .putNull("totalCostYuan").putNull("safetyIntervalDays");
        return batch(field,json.createArrayNode().add(event));
    }

    List<Card> propose(FieldVO field,String message,AgronomistAgent.Report agro,OperationsAgent.Preview plan,
                       LocalDate today,boolean rehearsal,AgentStrategyMode mode) {
        long id=field.id();
        var payload=json.createObjectNode().put("fieldId",id);
        if (agro.safety().blocked()) {
            var veto=card("VETOED_BLOCKED",payload.put("message",message),String.join("；",agro.safety().reasons()));
            boolean harvest="TIMELY_HARVEST".equals(plan.action()) || agro.safety().alternative().contains("起收");
            return List.of(veto,schedule(id,today,harvest?"HARVEST":"DRAIN",agro.safety().alternative()));
        }
        return switch (plan.action()) {
            case "IRRIGATION_AND_CALCIUM" -> {
                var task=task(field,plan,rehearsal,mode);
                if (task==null) yield List.of();
                yield plan.calciumNitrateKg()==null ? List.of(task,draft(field,false)) : List.of(task);
            }
            case "SPRAY_AND_GROWTH_CONTROL" -> "rain_wait".equals(agro.radar().growthControl().status())
                    ? List.of(schedule(id,today,"DRAIN","先清沟排涝，晴窗后复核植保条件"))
                    : List.of(draft(field,true));
            case "TIMELY_HARVEST" -> List.of(schedule(id,today,"HARVEST","复核成熟度，择晴起收与摊晒"));
            default -> List.of();
        };
    }

    Card draft(FieldVO field,boolean spray) {
        return draft(field,spray,spray ? prescriptions.recommendedPestCode(field.id()) : null,
                field.name()+(spray?" · 精准植保":" · 变量补钙"));
    }

    Card draft(FieldVO field,boolean spray,String targetPestCode,String customTitle) {
        int target=db.sql("SELECT target_yield_kg_per_mu FROM field_economics_profile WHERE field_id=:f")
                .param("f",field.id()).query(Integer.class).optional().orElse(350);
        var payload=json.createObjectNode().put("fieldId",field.id()).put("mapType",spray?"spray":"fertilize")
                .put("title",customTitle).put("growthStage",field.currentGrowthStage())
                .put("targetPestCode",targetPestCode)
                .put("targetYieldKgMu",Math.clamp(target,200,600));
        return card("PRESCRIPTION_DRAFT",payload,null);
    }

    Card task(FieldVO field,OperationsAgent.Preview plan,boolean rehearsal,AgentStrategyMode mode) {
        var payload=json.createObjectNode().put("fieldId",field.id())
                .put("maxConcentrationPct",mode==AgentStrategyMode.ECO_GREEN ? 0.4 : 0.5);
        var planned=irrigation(payload,field,plan,rehearsal);
        return planned==null ? null : card("IRRIGATION_TASK",planned,null);
    }

    record Device(long id,int zones,BigDecimal flow) {
        int zoneCount(BigDecimal coverage) {
            return Math.max(1,coverage.multiply(BigDecimal.valueOf(zones)).intValue());
        }
        BigDecimal capacity(BigDecimal coverage) {
            return flow.multiply(BigDecimal.valueOf(240L*zoneCount(coverage))).movePointLeft(3);
        }
        BigDecimal hourly(BigDecimal coverage) {
            return flow.multiply(BigDecimal.valueOf(60L*zoneCount(coverage))).movePointLeft(3);
        }
    }
    java.util.Optional<Device> device(FieldVO field,boolean rehearsal) {
        return db.sql("""
                SELECT id,zone_count,max_flow_lmin FROM irrigation_device
                WHERE field_id=:field AND online AND status='active' AND zone_count>0 AND max_flow_lmin>0
                    AND current_phase IS DISTINCT FROM 'fault' AND (NOT :demo OR access_mode='simulated')
                ORDER BY id LIMIT 1
                """).param("field",field.id()).param("demo",rehearsal)
                .query((r,n)->new Device(r.getLong(1),r.getInt(2),r.getBigDecimal(3))).optional();
    }

    BigDecimal waterScale(long field) { return memories.scale(field).orElse(BigDecimal.ONE); }

    static final BigDecimal MIN_BATCH_WATER=new BigDecimal("0.01");
    static final String LOW_FLOW_MESSAGE="当前水量或控制器流量过低，无法生成有效的首批水肥任务";

    private ObjectNode irrigation(ObjectNode payload,FieldVO field,OperationsAgent.Preview plan,boolean rehearsal) {
        var device=device(field,rehearsal);
        var area=field.areaMu().multiply(plan.coverage());
        var water=plan.totalWaterM3().setScale(2,RoundingMode.HALF_UP);
        var advisory=plan.advisory();
        var mass=plan.calciumNitrateKg();
        var quotaPerMu=plan.waterM3PerTreatedMu();
        var factor=memories.scale(field.id());
        payload.put("treatedAreaMu",area).put("waterM3PerMu",quotaPerMu).put("totalWaterM3",water)
                .putNull("deviceId").putNull("durationMin").put("acknowledgeWarnings",false).putArray("zoneIds");
        if (device.isPresent()) {
            var d=device.get();
            int count=d.zoneCount(plan.coverage());
            payload.put("deviceId",d.id()).set("zoneIds",json.valueToTree(IntStream.rangeClosed(1,count).toArray()));
            payload.put("maxFlowLMin",d.flow());
            var capacity=d.capacity(plan.coverage());
            if (capacity.compareTo(MIN_BATCH_WATER)<0) return null;
            if (water.compareTo(capacity)>0) {
                var single=capacity.setScale(2,RoundingMode.DOWN);
                var quota=single.divide(area,10,RoundingMode.DOWN);
                if (mass!=null) mass=mass.multiply(single).divide(water,2,RoundingMode.DOWN);
                payload.put("planTotalWaterM3",water).put("waterM3PerMu",quota).put("totalWaterM3",single);
                water=single;
                quotaPerMu=quota;
                advisory+="。按控制器流量拆分，本次只派发首批，余量需另行复核";
            }
            if (factor.isPresent()) {
                var baseline=water;
                payload.put("baselineWaterM3",baseline);
                var scaledQuota=quotaPerMu.multiply(factor.get());
                var scaledWater=area.multiply(scaledQuota).setScale(2,RoundingMode.HALF_UP);
                if (scaledWater.compareTo(capacity)>0) {
                    scaledWater=capacity.setScale(2,RoundingMode.DOWN);
                    scaledQuota=scaledWater.divide(area,10,RoundingMode.DOWN);
                }
                if (mass!=null && scaledWater.compareTo(baseline)<0 && baseline.signum()>0)
                    mass=mass.multiply(scaledWater).divide(baseline,2,RoundingMode.DOWN);
                water=scaledWater;
                quotaPerMu=scaledQuota;
                payload.put("waterM3PerMu",quotaPerMu).put("totalWaterM3",water);
                advisory+="。已按地块习惯记忆调整灌水定额（可在地块记忆中随时关闭）";
            }
            payload.put("durationMin",IrrigationContext.durationMinutes(water,d.flow(),count));
            if (plan.coverage().compareTo(BigDecimal.ONE)<0) advisory+="。半田方案须核对实际阀区";
        } else {
            if (factor.isPresent()) {
                payload.put("baselineWaterM3",water);
                quotaPerMu=quotaPerMu.multiply(factor.get());
                water=area.multiply(quotaPerMu).setScale(2,RoundingMode.HALF_UP);
                if (mass!=null && factor.get().compareTo(BigDecimal.ONE)<0)
                    mass=mass.multiply(factor.get()).setScale(2,RoundingMode.DOWN);
                payload.put("waterM3PerMu",quotaPerMu).put("totalWaterM3",water);
                advisory+="。已按地块习惯记忆调整灌水定额（可在地块记忆中随时关闭）";
            }
            advisory+="。请选择该地块在线"+(rehearsal?"模拟":"")+"控制器并核对阀区与时长";
        }
        if (water.signum()<=0) return null;
        payload.put("mode","water_only").putNull("fertilizer").put("advisory",advisory);
        if (mass!=null && mass.signum()>0) {
            payload.put("mode","fertigation").putObject("fertilizer").put("name","水溶硝酸钙")
                    .put("calciumNitrateKg",mass).put("concentrationPct",mass.divide(water.movePointRight(1),6,RoundingMode.CEILING));
        }
        return payload;
    }
}
