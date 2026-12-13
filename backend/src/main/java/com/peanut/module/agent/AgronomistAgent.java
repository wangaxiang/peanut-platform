package com.peanut.module.agent;

import com.peanut.module.field.*;
import com.peanut.module.irrigation.IrrigationAgronomyGuard;
import com.peanut.module.knowledge.KnowledgeModelClient;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
class AgronomistAgent {
    record Safety(boolean blocked, String level, List<String> reasons, String alternative,
                  BigDecimal sevenDayAvoidableLossYuanPerMu, String lossBasis) {}
    record Report(PeanutAgronomyRadar.RadarReport radar, Safety safety, boolean holdIrrigation,
                  List<KnowledgeModelClient.Hit> passages, AgentStep step) {}
    private final PeanutAgronomyRadar radar;
    private final IrrigationAgronomyGuard guard;
    private final KnowledgeModelClient knowledge;
    AgronomistAgent(PeanutAgronomyRadar radar, IrrigationAgronomyGuard guard, KnowledgeModelClient knowledge) {
        this.radar = radar; this.guard = guard; this.knowledge = knowledge;
    }
    Report read(FieldVO field, String message, boolean heavy, boolean irrigation, ScoutAgent.Reading scout, PeanutYieldEngine.Evaluation base) {
        long start = System.nanoTime();
        var report = radar.read(field.id());
        var guards = guard.evaluate(field.id(), new IrrigationAgronomyGuard.Task("water_only",0,null,null));
        var risks = new ArrayList<String>();
        guards.stream().filter(g -> g.level().equals("block") || List.of("rain_skip","wet_full_pod","wet_soil").contains(g.code()))
                .map(IrrigationAgronomyGuard.Guardrail::message).forEach(risks::add);
        boolean late = "饱果期".equals(report.growthStage()) || "收获期".equals(report.growthStage());
        if (late && List.of("high","medium").contains(report.aflatoxin().level())) risks.add(report.aflatoxin().headline());
        if (scout.rainRisk()) risks.add("未来 48 小时降雨概率达到 60% 或累计降水达到 10 mm");
        boolean blocked = heavy && !risks.isEmpty()
                || irrigation && guards.stream().anyMatch(g -> "block".equals(g.level()));
        String alternative = late ? "控水降湿，按成熟度和晴窗安排起收与摊晒" : "顺延补水，清沟排水，待墒情复核后轻滴";
        var safety = new Safety(blocked,blocked ? "BLOCK" : "PASS",List.copyOf(risks),risks.isEmpty() ? null : alternative,
                base.sevenDayOutlook().avoidableLossYuanPerMu(),"SCYR 继续观察七天的可避免损失，未单独建模漫灌损失");
        List<KnowledgeModelClient.Hit> hits;
        var flags = new ArrayList<>(risks);
        if (message==null) hits=List.of(); // 排班与哨兵只需确定性判定，无需逐田检索文献。
        else try {
            hits = knowledge.search(message,field.variety() == null ? "" : field.variety(),java.util.Objects.toString(report.growthStage(),"未定生育期"))
                    .hits().stream().filter(KnowledgeModelClient.Hit::passedThreshold).toList();
        } catch (org.springframework.web.server.ResponseStatusException unavailable) {
            if (!unavailable.getStatusCode().is5xxServerError()) throw unavailable;
            hits = List.of();
            flags.add("资料检索暂不可用，本轮仅使用地块证据");
        }
        var step = AgentStep.finish(start,"agronomist","花生农艺专家",blocked ? "安全否决" : "农艺研判",blocked ? "veto" : risks.isEmpty() ? "ok" : "warn",
                blocked ? String.join("；",risks) + "。" + safety.alternative() : report.priorityAction().summary(),
                java.util.Map.of("radar",report,"guardrails",guards,"safetyVeto",safety,"ragHitCount",hits.size()),flags);
        return new Report(report,safety,!risks.isEmpty(),hits,step);
    }
}
