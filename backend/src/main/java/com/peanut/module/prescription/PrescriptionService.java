package com.peanut.module.prescription;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PrescriptionService {
    private static final Set<String> DORMANT=Set.of("收获期","已收获","休耕","已收获/休耕");
    private static final Set<String> REFRESHED=Set.of("rotation","duplicate_operation","custom_chemical",
            "wind","rain","heat","harvest_stage","harvest_near","weather_unavailable","growth_stage_changed",
            "application_method","no_threshold_exceeded","freeze","low_temp","rain_forecast_48h");
    private final PrescriptionStore store;
    private final PrescriptionContext context;
    private final PrescriptionEngine engine;
    private final PrescriptionExecution execution;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final PrescriptionAccess access;

    PrescriptionService(PrescriptionStore store,PrescriptionContext context,PrescriptionEngine engine,
                        PrescriptionExecution execution,JdbcClient jdbc,ObjectMapper json,Clock clock,PrescriptionAccess access) {
        this.store=store;
        this.context=context;
        this.engine=engine;
        this.execution=execution;
        this.jdbc=jdbc;
        this.json=json;
        this.clock=clock;
        this.access=access;
    }

    @Transactional
    public ObjectNode demoDevice(long field,String mapType) {
        boolean spray="spray".equals(mapType);
        long id=jdbc.sql("""
                INSERT INTO patrol_device(field_id,device_type,device_sn,device_name,access_mode,status,
                                          online,protocol,last_seen_at,capabilities)
                SELECT id,:type,:sn,left(name,100-char_length(:suffix)) || :suffix,'simulated','active',true,'simulator',now(),
                       jsonb_build_object(CAST(:cap AS text),true)
                FROM field WHERE id=:field
                ON CONFLICT(device_sn) DO UPDATE SET status='active',online=true,last_seen_at=now(),
                    device_name=EXCLUDED.device_name,protocol='simulator',
                    capabilities=patrol_device.capabilities || EXCLUDED.capabilities
                WHERE patrol_device.access_mode='simulated' AND patrol_device.field_id=EXCLUDED.field_id
                    AND patrol_device.device_type=EXCLUDED.device_type
                RETURNING id
                """).param("field",field).param("type",spray?"sprayer_drone":"variable_spreader")
                .param("sn","SIM-RX-"+field+(spray?"-SPRAY":"-FERT"))
                .param("suffix",spray?"·模拟植保无人机":"·模拟变量撒施机")
                .param("cap","prescription_"+mapType).query(Long.class).optional()
                .orElseThrow(()->PrescriptionAccess.bad("设备编号已被占用，请核对设备台账"));
        return context.load(field).devices().stream().filter(d->d.path("id").asLong()==id)
                .findFirst().orElseThrow(()->PrescriptionAccess.bad("模拟农机未就绪"));
    }

    public static String pestCode(String name) {
        return PrescriptionContext.PESTS.stream().filter(p -> p.name().equals(name) || p.code().equals(name))
                .map(PrescriptionContext.Pest::code).findFirst().orElse(null);
    }

    public String recommendedPestCode(long fieldId) {
        var input=context.load(fieldId);
        if (input.recommendedPest()!=null) return input.recommendedPest().code();
        return input.pestCounts().entrySet().stream()
                .max(java.util.Map.Entry.comparingByValue())
                .map(java.util.Map.Entry::getKey)
                .orElse(null);
    }

    @Transactional
    public ObjectNode create(HttpServletRequest req,PrescriptionApi.Create data) {
        access.check(req,data.fieldId(),true);
        return create(data,access.actor(req));
    }

    @Transactional
    public ObjectNode createInternal(PrescriptionApi.Create data) {
        return create(data,"agri-agent-autonomy");
    }

    private ObjectNode create(PrescriptionApi.Create data,String actor) {
        var input=context.load(data.fieldId());
        var row=json.createObjectNode().put("field_id",data.fieldId()).put("map_type",data.mapType());
        row.put("title",data.title());
        String stage=data.growthStage()!=null?data.growthStage():input.field().path("growthStage").textValue();
        if (stage==null || "未播种".equals(stage)) throw PrescriptionAccess.bad("请先填写适用的花生生育期");
        row.put("growth_stage",stage);
        row.put("source_mode",data.sourceMode());
        row.put("applicator_mode",data.applicatorMode()==null?"drone":data.applicatorMode());
        row.put("grid_size_m",data.gridSizeM()==null?15:data.gridSizeM());
        row.put("water_volume_l_per_mu",data.waterVolumeLPerMu());
        String pest=data.targetPestCode();
        if ((pest==null || pest.isBlank()) && "spray".equals(data.mapType())) {
            if (input.recommendedPest()!=null) pest=input.recommendedPest().code();
            else pest=input.pestCounts().entrySet().stream()
                    .max(java.util.Map.Entry.comparingByValue())
                    .map(java.util.Map.Entry::getKey)
                    .orElse("leaf_spot");
        }
        row.put("target_pest_code",pest);

        var payload=engine.calculationInput(row);
        payload.put("grid_size_m",row.path("grid_size_m").asInt());
        payload.set("field_geojson",input.field().get("geometry"));
        payload.set("weather",input.weather());
        payload.set("days_to_harvest",input.field().get("daysToHarvest"));
        payload.set("soil_points",json.valueToTree(context.realSoil(input)));
        String soil=input.field().path("soilType").textValue();
        if (soil!=null) payload.put("soil_type","粘壤土".equals(soil)?"黏壤土":soil);
        final String selected=pest;
        boolean demo="spray".equals(data.mapType()) && Boolean.TRUE.equals(data.includeSimulatedHotspots());
        var points=input.hotspots().stream().filter(h->(demo || !h.path("simulated").asBoolean())
                && selected!=null && selected.equals(h.path("pestCode").asText())).toList();
        payload.set("pest_hotspots",json.valueToTree(points.stream()
                .map(h->java.util.Map.of("lng",h.get("lng"),"lat",h.get("lat"))).toList()));
        String ndvi=context.flightPath(data.fieldId(),data.flightId(),input.flights());
        Long flight=data.flightId();
        if (flight==null && ndvi!=null) flight=input.flights().getFirst().path("id").longValue();
        row.put("flight_id",flight);
        if (ndvi!=null) payload.put("ndvi_path",ndvi);
        int target=data.targetYieldKgMu()==null?350:data.targetYieldKgMu();
        payload.put("target_yield_kg_mu",target);
        var generated=engine.generate(payload);
        if (!generated.path("zones").isObject() || !(generated.path("summary") instanceof ObjectNode summary)
                || !generated.path("guardrails").isArray() || !generated.path("sourceMode").isTextual())
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"空间引擎返回不完整");
        row.set("zones",generated.get("zones"));
        row.set("original_zones",generated.get("zones"));
        row.put("source_mode",generated.path("sourceMode").textValue());
        var recommended=generated.path("recommendedChemical");
        row.put("chemical_name",data.chemicalName()==null?recommended.path("name").textValue():data.chemicalName().strip());
        summary.put("targetYieldKgMu",target);
        summary.set("recommendedChemical",recommended.isMissingNode()?null:recommended);
        summary.set("rotationAlternatives",generated.get("rotationAlternatives"));
        row.set("summary",summary);
        if ("pest_hotspot".equals(generated.path("sourceMode").asText())
                && points.stream().anyMatch(h->h.path("simulated").asBoolean())) {
            ((ArrayNode) generated.get("guardrails")).addObject().put("level","warn").put("code","simulated_hotspots")
                    .put("message","处方包含演示样本病虫落点，仅用于演练演示，实际田间施药前请实地复核。");
        }
        row.set("guardrails",generated.get("guardrails"));
        refreshRules(row,input.field(),input.weather(),input.history());
        return insert(row,"created",actor,json.createObjectNode());
    }

    @Transactional
    public ObjectNode edit(HttpServletRequest req,long id,PrescriptionApi.Edit data) {
        var row=writable(req,id);
        requireStatus(row,"draft");
        boolean reset=data==null;
        if (reset) {
            if (!row.path("original_zones").isObject()) throw PrescriptionAccess.conflict("该历史草稿没有保存算法分区");
            row.set("zones",row.get("original_zones").deepCopy());
        } else {
            row.set("zones",editedZones(row.path("zones"),data.zones(),text(row,"map_type")));
            if (data.title()!=null) row.put("title",data.title());
            if (data.chemicalName()!=null) row.put("chemical_name",data.chemicalName().strip());
            if (data.applicatorMode()!=null) row.put("applicator_mode",data.applicatorMode());
            if (data.waterVolumeLPerMu()!=null) {
                row.put("water_volume_l_per_mu",data.waterVolumeLPerMu());
                if ("spray".equals(text(row,"map_type"))) {
                    for (var zone:row.path("zones").path("features")) {
                        var props=(ObjectNode)zone.get("properties");
                        props.put("water_l_per_mu","skip".equals(text(props,"rate_level"))?BigDecimal.ZERO:data.waterVolumeLPerMu());
                    }
                }
            }
        }
        engine.recalculate(row);
        long field=row.path("field_id").longValue();
        var profile=context.profile(field);
        refreshRules(row,profile,context.weather(field,profile),context.history(field));
        store.edit(id,row);
        store.log(id,reset?"zones_reset":"zones_edited","draft","draft",access.actor(req),json.createObjectNode());
        return store.detail(store.require(id,false));
    }

    private ObjectNode editedZones(JsonNode stored,JsonNode supplied,String type) {
        if (!supplied.path("features").isArray() || !"FeatureCollection".equals(text(supplied,"type"))
                || !stored.path("features").isArray() || supplied.path("features").size()!=stored.path("features").size()) {
            throw PrescriptionAccess.bad("编辑必须保留处方的全部网格");
        }
        var overrides=new HashMap<Long,JsonNode>();
        for (var zone:supplied.get("features")) {
            var props=zone.path("properties");
            var id=props.path("zone_id");
            if (!id.isIntegralNumber() || !id.canConvertToLong() || overrides.put(id.longValue(),props)!=null)
                throw PrescriptionAccess.bad("网格编号缺失或重复");
        }
        ObjectNode zones=stored.deepCopy();
        var editable="spray".equals(type)?List.of("dose_per_mu","water_l_per_mu"):
                List.of("amount_n","amount_p","amount_k","amount_ca");
        for (var zone:zones.get("features")) {
            var props=(ObjectNode)zone.get("properties");
            var update=overrides.get(props.path("zone_id").longValue());
            if (update==null) throw PrescriptionAccess.bad("存在未知网格编号");
            if (!Set.of("skip","low","medium","high").contains(update.path("rate_level").asText()))
                throw PrescriptionAccess.bad("分区作业等级无效");
            props.set("rate_level",update.get("rate_level"));
            for (String key:editable) {
                var value=update.path(key);
                if (!value.isNumber() || !Double.isFinite(value.doubleValue()) || value.doubleValue()<0)
                    throw PrescriptionAccess.bad("分区剂量和兑水量必须是非负数");
                if ("skip".equals(text(props,"rate_level"))) props.put(key,0);
                else props.set(key,value);
            }
        }
        return zones;
    }

    @Transactional
    public ObjectNode duplicate(HttpServletRequest req,long id) {
        var row=writable(req,id);
        long field=row.path("field_id").longValue();
        var profile=context.profile(field);
        var initial=row.path("original_zones");
        if (!initial.isObject()) row.set("original_zones",row.get("zones"));
        refreshRules(row,profile,context.weather(field,profile),context.history(field));
        return insert(row,"duplicated",access.actor(req),json.createObjectNode().put("sourcePrescriptionId",id));
    }

    private ObjectNode insert(ObjectNode row,String event,String actor,ObjectNode payload) {
        long id=store.insert(row);
        store.log(id,event,null,"draft",actor,payload);
        return store.detail(store.require(id,false));
    }

    @Transactional
    public void delete(HttpServletRequest req,long id) {
        var row=writable(req,id);
        String status=text(row,"status");
        if (!"draft".equals(status) && !("cancelled".equals(status) && !row.hasNonNull("confirmed_at")))
            throw PrescriptionAccess.conflict("已确认或执行的处方必须保留台账");
        jdbc.sql("DELETE FROM prescription_map WHERE id=:id").param("id",id).update();
    }

    @Transactional
    public ObjectNode confirm(HttpServletRequest req,long id,PrescriptionApi.Confirm data) {
        return confirm(writable(req,id),data,access.admin(req),access.actor(req));
    }

    public static boolean automaticSprayAllowed(JsonNode rules) {
        if (!rules.isArray() || rules.isEmpty()) return false;
        for (var rule:rules) {
            String level=rule.path("level").asText();
            // Every spray map carries this standard label notice. Other warnings need review.
            if ("ok".equals(level) || ("warn".equals(level) && "pesticide_label".equals(rule.path("code").asText()))) continue;
            return false;
        }
        return true;
    }

    @Transactional
    public boolean confirmAutomaticSpray(long field,long id) {
        var row=store.require(id,true);
        if (row.path("field_id").asLong()!=field || !"spray".equals(row.path("map_type").asText())
                || !"draft".equals(row.path("status").asText())) return false;
        var device=jdbc.sql("""
                SELECT d.id FROM patrol_device d JOIN iot_device_type t ON t.code=d.device_type
                WHERE d.field_id=:field AND d.status='active' AND d.online
                    AND access_mode='real' AND device_type IN ('sprayer_drone','variable_spreader')
                    AND (t.capability_schema||d.capabilities)->>'prescription_spray'='true'
                ORDER BY d.id LIMIT 1 FOR UPDATE OF d
                """).param("field",field).query(Long.class).optional();
        if (device.isEmpty()) return false;
        confirm(row,new PrescriptionApi.Confirm("mqtt_device",device.get(),true,null),false,"agri-agent-autonomy");
        return true;
    }

    private ObjectNode confirm(ObjectNode row,PrescriptionApi.Confirm data,boolean admin,String actor) {
        requireStatus(row,"draft");
        long field=row.path("field_id").longValue();
        // Serialize confirmations for the same field before evaluating recent work.
        jdbc.sql("SELECT id FROM field WHERE id=:field FOR UPDATE").param("field",field).query(Long.class).single();
        var profile=context.profile(field);
        refreshRules(row,profile,context.weather(field,profile),context.history(field));
        if ("agri-agent-autonomy".equals(actor) && !automaticSprayAllowed(row.path("guardrails")))
            throw PrescriptionAccess.conflict("处方需人工复核");
        enforceGuards(row.path("guardrails"),data,admin);
        boolean mqtt="mqtt_device".equals(data.executionMode());
        if (!mqtt && data.deviceId()!=null) throw PrescriptionAccess.bad("仅设备执行模式可选择设备");
        var device=mqtt?execution.requireDevice(row,data.deviceId()):null;
        return execution.confirm(row,data,device,actor);
    }

    static void enforceGuards(JsonNode rules,PrescriptionApi.Confirm data,boolean admin) {
        boolean warn=false,block=false;
        for (var rule:rules) {
            warn|="warn".equals(rule.path("level").asText());
            block|="block".equals(rule.path("level").asText());
        }
        if (block && (!admin || data.overrideBlockReason()==null || data.overrideBlockReason().isBlank()))
            throw PrescriptionAccess.conflict("存在阻断护栏，需要管理员填写特批理由");
        if (warn && !data.acknowledgeWarnings()) throw PrescriptionAccess.bad("请阅读并确认作业提醒");
    }

    @Transactional
    public ObjectNode complete(HttpServletRequest req,long id,PrescriptionApi.Complete data) {
        var row=writable(req,id);
        if ("executed".equals(text(row,"status")) && !"mqtt_device".equals(text(row,"execution_mode"))) return store.detail(row);
        requireStatus(row,"confirmed");
        if (!Set.of("manual_record","offline_export").contains(row.path("execution_mode").asText()))
            throw PrescriptionAccess.conflict("设备执行由 MQTT 回执完工");
        return execution.manual(row,data,access.actor(req));
    }

    @Transactional
    public ObjectNode cancel(HttpServletRequest req,long id) {
        var row=writable(req,id);
        if (!Set.of("draft","confirmed").contains(row.path("status").asText()))
            throw PrescriptionAccess.conflict("仅草稿或已确认处方可取消");
        return execution.cancel(row,access.actor(req));
    }

    void refreshRules(ObjectNode row,JsonNode profile,JsonNode weather,List<ObjectNode> history) {
        var rules=json.createArrayNode();
        row.path("guardrails").forEach(rule->{if (!REFRESHED.contains(rule.path("code").asText())) rules.add(rule);});
        boolean spray="spray".equals(text(row,"map_type"));
        String stage=profile.path("growthStage").asText();
        if (DORMANT.contains(stage) || DORMANT.contains(row.path("growth_stage").asText()))
            rule(rules,"block","harvest_stage","当前为收获期、已收获或休耕，停止作业");
        else if (!stage.isBlank() && !stage.equals(text(row,"growth_stage")))
            rule(rules,"warn","growth_stage_changed","处方生育期与当前地块生育期不同，请复核剂量");
        if (profile.path("daysToHarvest").isNumber() && profile.path("daysToHarvest").asLong()<14)
            rule(rules,"block","harvest_near","距预计收获不足14天，暂缓作业");
        var wind=weather.path("wind_speed_m_s");
        var prob=weather.path("rain_probability_pct");
        var rain=weather.path("rainfall_mm");
        if (spray && wind.isNumber() && wind.asDouble()>4) rule(rules,"block","wind","风速超过4.0 m/s，暂停施药");
        if (weather.path("is_raining").asBoolean() || prob.isNumber() && prob.asDouble()>=60 || rain.isNumber() && rain.asDouble()>0)
            rule(rules,"block","rain","正在降雨或降雨概率达到60%，暂停作业");
        else if (weather.path("forecast_max_rain_prob_48h_pct").asDouble()>=60)
            rule(rules,"warn","rain_forecast_48h","未来 48 小时降水/降雪概率达 60% 以上，存在养分淋溶或药液冲刷风险，建议避开降水窗口");
        var temperature=weather.path("temperature_c");
        if (temperature.isNumber()) {
            double value=temperature.asDouble();
            if (value<=0) rule(rules,"block","freeze","当前气温 ≤ 0°C 处于冰冻低温期，根系停滞且易产生药害/肥害，暂停露地施肥与施药");
            else if (value<12) rule(rules,"warn","low_temp","当前气温低于花生有效生长基温 12°C，吸收效率偏低，建议待气温回升后作业");
            else if (value>32) rule(rules,"warn","heat","气温超过32°C，建议避开高温时段");
        }
        if (spray && (!wind.isNumber() || !prob.isNumber() && !rain.isNumber()))
            rule(rules,"warn","weather_unavailable","实时风速或降雨数据不完整，作业前请现场复核");
        var summary=row.path("summary");
        if (spray) {
            String method=summary.path("recommendedChemical").path("application_method").asText();
            if (!method.isBlank() && !"叶面喷雾".equals(method))
                rule(rules,"drone".equals(text(row,"applicator_mode"))?"block":"warn","application_method",
                        "该参考方案需"+method+"，请核对设备与标签要求");
            String chemical=normalize(text(row,"chemical_name"));
            if (!chemical.isEmpty() && !chemical.equals(normalize(text(summary.path("recommendedChemical"),"name"))))
                rule(rules,"warn","custom_chemical","药剂已修改，请按新制剂的登记标签复核剂量、单位和安全间隔期");
        }
        applyHistory(rules,row,history);
        if (rules.isEmpty()) rule(rules,"ok","no_threshold_exceeded","已提供的数据未触发作业阈值");
        row.set("guardrails",rules);
    }

    private void applyHistory(ArrayNode rules,JsonNode row,List<ObjectNode> history) {
        String type=text(row,"map_type");
        String chemical=normalize(text(row,"chemical_name"));
        var now=clock.instant();
        boolean duplicate=false,rotation=false;
        for (var item:history) {
            if (item.path("simulated").asBoolean() || !type.equals(item.path("mapType").asText())
                    || !item.path("operationAt").isTextual()) continue;
            var at=OffsetDateTime.parse(item.path("operationAt").asText()).toInstant();
            if (!at.isAfter(now) && !at.isBefore(now.minus(java.time.Duration.ofDays(5)))) duplicate=true;
            if ("spray".equals(type) && "executed".equals(text(item,"status")) && !chemical.isEmpty()
                    && !at.isBefore(now.minus(java.time.Duration.ofDays(21))) && !at.isAfter(now)
                    && (chemical.equals(normalize(text(item,"chemicalName"))) || !item.hasNonNull("chemicalName")
                    && normalize(text(item,"remark")).contains(chemical))) rotation=true;
        }
        if (duplicate) rule(rules,"warn","duplicate_operation","该地块近5天已有同类型作业，请核对是否重复施用");
        if (rotation) {
            var rule=rule(rules,"warn","rotation","该地块近21天已施用相同药剂，请按作用机制轮换");
            rule.set("rotationAlternatives",row.path("summary").path("rotationAlternatives").isArray()
                    ?row.path("summary").get("rotationAlternatives"):json.createArrayNode());
        }
    }

    private ObjectNode rule(ArrayNode rules,String level,String code,String message) {
        var rule=json.createObjectNode().put("level",level).put("code",code).put("message",message);
        rules.add(rule);
        return rule;
    }

    private ObjectNode writable(HttpServletRequest req,long id) {
        var row=store.require(id,true);
        access.check(req,row.path("field_id").longValue(),true);
        return row;
    }

    private static void requireStatus(JsonNode row,String status) {
        if (!status.equals(text(row,"status"))) throw PrescriptionAccess.conflict("当前处方状态不允许此操作");
    }

    private static String normalize(String s) {
        return s==null?"":s.strip().toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode node,String key) {
        return node.path(key).textValue();
    }
}
