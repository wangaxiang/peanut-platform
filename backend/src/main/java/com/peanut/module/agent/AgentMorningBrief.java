package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.module.field.*;
import com.peanut.module.knowledge.KnowledgeModelClient;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
class AgentMorningBrief {
    private final FieldOverview overview;
    private final FieldWeather weather;
    private final KnowledgeModelClient model;
    private final AgentAutonomyStore store;
    private final Clock clock;
    private record Key(long field,String scene) {}
    private record Brief(Map<String,Object> facts,String text) {}
    private final Map<Key,Brief> cache=new ConcurrentHashMap<>();

    AgentMorningBrief(FieldOverview overview,FieldWeather weather,KnowledgeModelClient model,
                      AgentAutonomyStore store,Clock clock) {
        this.overview=overview;
        this.weather=weather;
        this.model=model;
        this.store=store;
        this.clock=clock.withZone(Agronomy.ZONE);
    }

    String read(FieldVO field,String scene,List<JsonNode> pending) {
        var today=LocalDate.now(clock);
        var data=new LinkedHashMap<String,Object>();
        data.put("date",today.toString());
        var name=field.name().replaceAll("(?i)ROI|L\\s*2|1\\s*[+＋]\\s*4","").strip();
        if (name.isBlank()) name="这块田";
        data.put("fieldName",name);
        data.put("pendingCount",pending.size());
        data.put("latestTasks",pending.stream().limit(3).map(x->label(x.path("actionType").asText())).toList());
        var soil=overview.metrics(List.of(field.id())).getFirst();
        var fc=soil.moistureStale() || !("real".equals(soil.moistureSource()) || !"live".equals(scene))?null:soil.relativeFcPct();
        var range=Agronomy.moistureRange(field.currentGrowthStage());
        String moisture=fc==null?"墒情还需到田里核实":fc<range.min()?"偏干":fc>range.max()?"偏湿":"墒情适宜";
        data.put("moistureLabel",moisture);
        if (fc!=null) data.put("moistureFc",Math.round(fc*10)/10.0);
        long alerts=soil.activeAlertCount();
        int pests="live".equals(scene)?store.recentPests(field.id(),OffsetDateTime.now(clock).minusDays(14)):0;
        var pendingPests="live".equals(scene)?store.pendingPests(field.id()):null;
        int pendingPestCount=pendingPests==null?0:pendingPests.count();
        String latestPest=pendingPests==null?null:pendingPests.latestName();
        boolean demoPestsOnly=pendingPestCount>0 && pendingPests.realCount()==0;
        data.put("activeAlertCount",alerts);
        data.put("recentPestCount",Math.max(pests,pendingPestCount));
        if (pendingPestCount>0) {
            data.put("pendingPestCount",pendingPestCount);
            if (latestPest!=null && !latestPest.isBlank()) data.put("latestPestName",latestPest);
            if (demoPestsOnly) data.put("pendingPestNote","含演示样本检出，需结合田间实况复核");
        }
        var forecast=weather.daily(field.id(),field.currentGrowthStage(),fc);
        String spray="天气资料不足，先别喷药";
        if (forecast!=null) {
            if (!forecast.days().isEmpty()) data.put("weather",forecast.days().getFirst());
            if (forecast.spray()!=null) spray=switch (forecast.spray().status()) {
                case "potential" -> "风雨条件尚可，喷药前再核对现场和产品标签";
                case "avoid","caution" -> "风雨条件不合适，先别喷药";
                default -> spray;
            };
        }
        if (store.safetyInterval(field.id())) spray="用药安全间隔还没过，请先核对产品标签";
        data.put("sprayWindow",spray);
        String pestNote=pendingPestCount>0
                ? ("待处置病虫害共"+pendingPestCount+"处"
                    +(latestPest!=null && !latestPest.isBlank()?"（最新检出「"+latestPest+"」）":"")
                    +(demoPestsOnly?"，含演示样本，请结合田间实况复核。":"，建议优先查看病斑与防控方案。"))
                : (pests>0?"最近有病虫检出，建议下田复查。":"");
        String fallback=name+"今天"+moisture+"，"+spray+"。"
                +(alerts>0?"还有"+alerts+"条告警，请先查看。":pestNote)
                +(pending.isEmpty()?"目前没有待确认的事项。":"有"+pending.size()+"件事等你确认，最新一项是"
                    +label(pending.getFirst().path("actionType").asText())+"。");
        return cache.compute(new Key(field.id(),scene),(key,old)->{
            if (old!=null && old.facts().equals(data)) return old;
            var response=model.morningBrief(data.get("fieldName").toString(),data);
            String text=response==null?"":response.path("briefing").asText("").strip();
            return new Brief(data,usable(text)?text:fallback);
        }).text();
    }

    static boolean usable(String text) {
        if (text.isBlank() || text.length()>280 || text.matches("(?is).*(ROI|L\\s*2|1\\s*[+＋]\\s*4|边际|协同方案|预计挽回损失).*")) return false;
        long sentences=text.codePoints().filter(c->"。！？!?".indexOf(c)>=0).count();
        return sentences>=2 && sentences<=3;
    }

    static String label(String type) {
        return switch(type) {
            case "PATROL_MISSION" -> "无人机巡田";
            case "ALERT_RESOLVE" -> "告警处理";
            case "PEST_REVIEW" -> "病虫复核";
            case "IRRIGATION_TASK" -> "滴灌任务";
            case "PRESCRIPTION_DRAFT" -> "变量处方";
            case "FARM_EVENT_BATCH" -> "农事记录";
            case "WATCHDOG_CREATE" -> "监测提醒";
            case "MEMORY_SAVE" -> "地块记忆";
            case "GROWTH_REPORT" -> "长势报告";
            default -> "田间作业";
        };
    }
}
