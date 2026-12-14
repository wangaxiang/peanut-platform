package com.peanut.module.field;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class SeasonStoryboardService {
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final List<Phase> PHASES = List.of(
            new Phase("emergence", "出苗期", "查苗补缺，保墒促齐苗", 0),
            new Phase("seedling", "苗期", "巡田查长势，促根壮苗", 14),
            new Phase("flowering", "花针期", "控氮补钙，护针入土", 25),
            new Phase("pod", "结荚期", "稳墒排涝，巡查旺长与叶斑", 55),
            new Phase("filling", "饱果期", "稳住根区墒情，关注荚果充实", 85),
            new Phase("harvest", "收获期", "抽样验熟，择晴起收晾晒", 120));
    private static final Map<String,String> FARM = Map.ofEntries(
            Map.entry("sow", "播种"),
            Map.entry("fertilize", "施肥"),
            Map.entry("spray", "施药"),
            Map.entry("harvest", "收获"),
            Map.entry("irrigate", "灌溉"),
            Map.entry("weed", "除草"),
            Map.entry("inspect", "田间巡检"),
            Map.entry("clearing", "清棵蹲苗"),
            Map.entry("drain", "清沟排涝"),
            Map.entry("growth_control", "化控防旺长"),
            Map.entry("foliar_calcium", "追钙与叶面肥"),
            Map.entry("mulch_weed", "起垄除草覆膜"),
            Map.entry("drying", "晾晒归仓"),
            Map.entry("other", "田间作业"));

    public record Scenario(boolean active, String code, String name, LocalDate simulatedDate) {}
    public record Summary(long fieldId, String fieldName, String variety, BigDecimal areaMu, LocalDate sowDate,
                          String currentStage, Long daysAfterSow, int varietyCycleDays, Integer progressPct,
                          BigDecimal totalWaterM3, long totalPrescriptions, long totalPestHandled, long totalFarmEvents,
                          long totalFlights, Scenario scenario) {}
    public record Counts(long irrigationCount, BigDecimal waterM3, long prescriptionCount, long pestCount,
                         long farmEventCount, long flightCount) {}
    public record Event(LocalDate date, String category, String title, String detail, boolean simulated, String route,
                        BigDecimal waterM3, Map<String,BigDecimal> actualNutrients,String agentBadge) {
        public Event(LocalDate date,String category,String title,String detail,boolean simulated,String route,
                     BigDecimal waterM3,Map<String,BigDecimal> actualNutrients) {
            this(date,category,title,detail,simulated,route,waterM3,actualNutrients,null);
        }
    }
    public record Stage(String code, String name, String dayRange, String agronomyFocus, String status,
                        Counts counts, List<Event> events) {}
    public record Storyboard(Summary summary, List<Stage> stages) {}
    private record Phase(String code, String name, String focus, int start) {}
    record Milestone(Event event, boolean pestHandled) {}

    private final FieldService fields;
    private final DemoScenarioService scenarios;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    SeasonStoryboardService(FieldService fields, DemoScenarioService scenarios, JdbcClient jdbc, ObjectMapper json, Clock clock) {
        this.fields = fields;
        this.scenarios = scenarios;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock.withZone(Agronomy.ZONE);
    }

    Storyboard read(long id) {
        return scenarios.with(scenarios.snapshot(), () -> {
            var field = fields.get(id);
            var scene = scenarios.status();
            var today = LocalDate.now(clock);
            var scenario = new Scenario(scene.active(), scene.code(), scene.name(), scene.simulatedDate());
            var sow = field.sowDate();
            var milestones = sow == null || sow.isAfter(today) ? List.<Milestone>of() : history(id, sow, today);
            return assemble(field, scenario, milestones);
        });
    }

    static Storyboard assemble(FieldVO field, Scenario scenario, List<Milestone> milestones) {
        int cycle = field.varietyCycleDays() > 0 ? field.varietyCycleDays() : 125;
        int current = phaseOf(field.currentGrowthStage());
        boolean harvested = Agronomy.HARVESTED.equals(field.currentGrowthStage());
        var groups = new ArrayList<List<Event>>();
        for (int i=0; i<PHASES.size(); i++) groups.add(new ArrayList<>());
        long handled = 0;
        for (var milestone : milestones) {
            var event = milestone.event();
            long day = ChronoUnit.DAYS.between(field.sowDate(), event.date());
            groups.get(phaseOf(Agronomy.stage(field.sowDate(), field.sowDate().plusDays(day), cycle, null, null, null)))
                    .add(event);
            if (milestone.pestHandled()) handled++;
        }
        var stages = new ArrayList<Stage>();
        for (int i=0; i<PHASES.size(); i++) {
            var phase = PHASES.get(i);
            int start = day(phase.start(), cycle);
            String range = i == PHASES.size()-1 ? "播后 %d 天起".formatted(start)
                    : "播后 %d–%d 天".formatted(start, day(PHASES.get(i+1).start(), cycle)-1);
            var events = List.copyOf(groups.get(i));
            stages.add(new Stage(phase.code(), phase.name(), range, phase.focus(), harvested || i < current ? "completed"
                    : i == current ? "current" : "upcoming", counts(events), events));
        }
        var total = counts(milestones.stream().map(Milestone::event).toList());
        var days = field.daysAfterSow();
        Integer progress = harvested ? Integer.valueOf(100) : days == null || days < 0 ? null
                : Integer.valueOf((int)Math.min(100, Math.round(days * 100.0/cycle)));
        var summary = new Summary(field.id(), field.name(), field.variety(), field.areaMu(), field.sowDate(),
                field.currentGrowthStage(), days, cycle, progress, total.waterM3(), total.prescriptionCount(), handled,
                total.farmEventCount(), total.flightCount(), scenario);
        return new Storyboard(summary, List.copyOf(stages));
    }

    private static int day(int reference, int cycle) {
        return reference == 14 ? 14 : (int)Math.ceil(reference*cycle/125.0);
    }

    private static int phaseOf(String name) {
        if ("播种期".equals(name)) return 0;
        for (int i=0; i<PHASES.size(); i++) if (PHASES.get(i).name().equals(name)) return i;
        return -1;
    }

    private static Counts counts(List<Event> events) {
        long irrigation=0, prescription=0, pest=0, farm=0, flight=0;
        BigDecimal water=ZERO;
        for (var event : events) {
            switch (event.category()) {
                case "irrigation" -> { irrigation++; if (event.waterM3()!=null) water=water.add(event.waterM3()); }
                case "prescription" -> prescription++;
                case "pest" -> pest++;
                case "farm" -> farm++;
                case "flight" -> flight++;
                case "agent_veto" -> { }
                default -> throw new IllegalStateException("Unknown milestone category");
            }
        }
        return new Counts(irrigation, FieldEconomicsService.rounded(water), prescription, pest, farm, flight);
    }

    private List<Milestone> history(long id, LocalDate sow, LocalDate today) {
        return jdbc.sql(SQL).param("id",id).param("sow",sow).param("today",today)
                .param("from",sow.atStartOfDay(Agronomy.ZONE).toOffsetDateTime())
                .param("to",today.plusDays(1).atStartOfDay(Agronomy.ZONE).toOffsetDateTime())
                .query((r,n) -> {
                    var category=r.getString("category");
                    var subtype=r.getString("subtype");
                    var status=r.getString("status");
                    long key=r.getLong("event_id");
                    LocalDate date=r.getObject("at",OffsetDateTime.class).atZoneSameInstant(Agronomy.ZONE).toLocalDate();
                    var amount=r.getBigDecimal("amount");
                    String title;
                    String detail;
                    String route;
                    Map<String,BigDecimal> nutrients=Map.of();
                    switch (category) {
                        case "agent_veto" -> {
                            title="农艺安全红线";
                            detail=r.getString("extra");
                            route="#/fields?fieldId="+id;
                        }
                        case "irrigation" -> {
                            title="fertigation".equals(subtype)?"水肥同施":"纯水灌溉";
                            detail=amount==null?"已完工 · 实灌量未回传":"已完工 · 实灌 "+formatted(amount)+" m³";
                            route="#/operations?tab=irrigation&fieldId="+id;
                            nutrients=nutrients(r.getString("extra"));
                        }
                        case "prescription" -> {
                            title="spray".equals(subtype)?"变量施药处方":"变量施肥处方";
                            detail=switch(status) { case "executed" -> "已完工"; case "executing" -> "执行中"; default -> "已确认"; };
                            if (amount!=null && amount.signum()>0) detail+=" · 覆盖 "+formatted(amount)+" 亩";
                            route="#/operations?fieldId="+id+"&prescriptionId="+key;
                        }
                        case "pest" -> {
                            title=subtype!=null && !subtype.isBlank()?subtype:"病虫害识别";
                            var sev=switch(r.getString("extra")==null?"":r.getString("extra")) {
                                case "high" -> "高风险";
                                case "medium" -> "中风险";
                                case "low" -> "轻度";
                                default -> "";
                            };
                            var handling=switch(status) { case "treated" -> "已处置"; case "confirmed" -> "已确认"; default -> "待处置"; };
                            detail=sev.isEmpty()?handling:sev+" · "+handling;
                            route="#/pest?fieldId="+id+"&detectionId="+key;
                        }
                        case "flight" -> {
                            title="无人机巡田";
                            detail="mapped".equals(status)?"已完成 · 已生成 NDVI":"已完成";
                            route="#/patrol/missions?fieldId="+id+"&flightId="+key;
                        }
                        default -> {
                            title=FARM.getOrDefault(subtype,"农事记录");
                            detail=farmDetail(amount, r.getString("extra"));
                            route="#/fields?fieldId="+id;
                        }
                    }
                    return new Milestone(new Event(date,category,title,detail,r.getBoolean("simulated"),route,
                            "irrigation".equals(category)?amount:null,nutrients,r.getString("agent_badge")), "pest".equals(category) && "treated".equals(status));
                }).list();
    }

    private static String formatted(BigDecimal value) {
        return FieldEconomicsService.rounded(value).stripTrailingZeros().toPlainString();
    }

    private static String farmDetail(BigDecimal amount, String extra) {
        String unit = "";
        String remark = "";
        if (extra != null) {
            int sep = extra.indexOf('\u001f');
            if (sep >= 0) {
                unit = extra.substring(0, sep).trim();
                remark = extra.substring(sep + 1).trim();
            } else {
                remark = extra.trim();
            }
        }
        if (remark.startsWith("【模拟执行】")) {
            remark = remark.substring("【模拟执行】".length()).trim();
        }
        var parts = new ArrayList<String>();
        if (amount != null && amount.signum() > 0) {
            parts.add(("元".equals(unit) ? "费用 " : "用量 ") + formatted(amount) + (unit.isEmpty() ? "" : " " + unit));
        }
        if (!remark.isEmpty()) {
            parts.add(remark.length() > 48 ? remark.substring(0, 48) + "…" : remark);
        }
        return parts.isEmpty() ? "田间农事已记录" : String.join(" · ", parts);
    }

    private Map<String,BigDecimal> nutrients(String value) {
        if (value==null) return Map.of();
        try {
            JsonNode node=json.readTree(value);
            var result=new LinkedHashMap<String,BigDecimal>();
            Map.of("nKg","n_kg","pKg","p_kg","kKg","k_kg","caKg","ca_kg").forEach((key,legacy)->{
                var mass=node.hasNonNull(key)?node.path(key):node.path(legacy);
                if (mass.isNumber()) result.put(key,FieldEconomicsService.rounded(mass.decimalValue()));
            });
            return result;
        } catch (JsonProcessingException e) { throw new IllegalStateException("Invalid controller nutrient record",e); }
    }

    private static final String SQL = """
            SELECT milestones.*,CASE WHEN category='agent_veto' THEN '红线拦截'
                WHEN EXISTS (SELECT 1 FROM agent_action_audit a WHERE a.field_id=:id AND a.status='EXECUTED'
                    AND a.linked_entity_type=CASE category WHEN 'irrigation' THEN 'IRRIGATION_TASK'
                        WHEN 'farm' THEN 'FARM_EVENT' WHEN 'prescription' THEN 'PRESCRIPTION_MAP' END
                    AND (a.linked_entity_id=event_id OR a.reflection_json->'entityIds' @> jsonb_build_array(event_id)))
                THEN 'Agent 协同' END agent_badge FROM (
                SELECT t.id event_id, 'irrigation' category, t.mode subtype, t.status,
                    coalesce(t.finished_at,t.created_at) at, t.actual_water_m3 amount, t.is_simulated simulated,
                    t.actual_fertilizer::text extra
                FROM irrigation_task t WHERE t.field_id=:id AND t.status='done'
                UNION ALL
                SELECT p.id, 'prescription', p.map_type, p.status, coalesce(p.executed_at,p.confirmed_at,p.created_at),
                    CASE WHEN jsonb_typeof(p.actual_summary->'coverageMu')='number' THEN (p.actual_summary->>'coverageMu')::numeric
                         WHEN jsonb_typeof(p.summary->'total_area_mu')='number' THEN (p.summary->>'total_area_mu')::numeric END,
                    coalesce(p.actual_summary->>'simulated'='true',d.access_mode='simulated',false), null
                FROM prescription_map p LEFT JOIN patrol_device d ON d.id=p.device_id
                WHERE p.field_id=:id AND p.status IN ('confirmed','executing','executed') AND p.map_type IN ('fertilize','spray')
                UNION ALL
                SELECT e.id, 'farm', e.event_type, '', e.event_date::timestamp AT TIME ZONE 'Asia/Shanghai', e.amount,
                    coalesce(e.remark LIKE '【模拟执行】%',false),
                    coalesce(e.unit,'') || chr(31) || coalesce(e.remark,'')
                FROM farm_event e WHERE e.field_id=:id AND e.event_date BETWEEN :sow AND :today
                    AND NOT EXISTS (SELECT 1 FROM irrigation_task t WHERE t.field_id=:id AND t.farm_event_id=e.id AND t.status='done'
                        AND coalesce(t.finished_at,t.created_at)>=:from AND coalesce(t.finished_at,t.created_at)<:to)
                    AND NOT EXISTS (SELECT 1 FROM prescription_map p WHERE p.field_id=:id AND p.farm_event_id=e.id
                        AND p.status IN ('confirmed','executing','executed')
                        AND coalesce(p.executed_at,p.confirmed_at,p.created_at)>=:from AND coalesce(p.executed_at,p.confirmed_at,p.created_at)<:to)
                UNION ALL
                SELECT d.id, 'pest',
                    coalesce(
                        nullif(trim(d.expert_pest_name), ''),
                        (SELECT string_agg(DISTINCT elem->>'name', '、')
                         FROM jsonb_array_elements(COALESCE(d.expert_boxes,
                             CASE WHEN jsonb_typeof(d.detections)='array' THEN d.detections ELSE '[]'::jsonb END)) elem
                         WHERE nullif(trim(elem->>'name'), '') IS NOT NULL),
                        ''
                    ),
                    d.handling_status, d.created_at, null, d.is_simulated, d.severity
                FROM pest_detection d WHERE d.field_id=:id AND d.expert_status<>'rejected' AND d.handling_status<>'ignored'
                UNION ALL
                SELECT p.id, 'flight', '', CASE WHEN p.ndvi_stats IS NOT NULL THEN 'mapped' ELSE '' END,
                    coalesce(p.end_time,p.start_time,p.created_at), null, coalesce(d.access_mode='simulated',false), null
                FROM patrol_flight p LEFT JOIN patrol_device d ON d.id=p.drone_device_id
                WHERE p.field_id=:id AND p.status='done'
                UNION ALL
                SELECT a.id,'agent_veto','',a.status,a.created_at,null,a.scenario_key<>'live',a.veto_reason
                FROM agent_action_audit a WHERE a.field_id=:id AND a.status='VETOED_BLOCKED'
            ) milestones WHERE at>=:from AND at<:to ORDER BY at DESC, category, event_id DESC
            """;
}
