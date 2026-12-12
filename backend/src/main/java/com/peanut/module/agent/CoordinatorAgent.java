package com.peanut.module.agent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
class CoordinatorAgent {
    record ConflictArbitration(String topic,List<String> opposingAgents,String tension,String resolution) {}
    List<ConflictArbitration> arbitrate(ScoutAgent.Reading scout, AgronomistAgent.Report agro, EconomistAgent.Report econ,
                                        BigDecimal budget, AgentStrategyMode mode) {
        var conflicts = new ArrayList<ConflictArbitration>();
        if (scout.dry(agro.radar().growthStage()) && scout.rainRisk())
            conflicts.add(new ConflictArbitration("旱情与降雨",List.of("scout","agronomist"),
                    "墒情偏低，但即将降雨可能导致涝渍","顺延灌水，先清沟，雨后重新测墒"));
        if (List.of("rain_wait","drought_hold").contains(agro.radar().growthControl().status()))
            conflicts.add(new ConflictArbitration("控旺与禁喷窗口",List.of("agronomist","operations"),
                    agro.radar().growthControl().headline(),agro.radar().growthControl().advice()));
        if (agro.safety().blocked())
            conflicts.add(new ConflictArbitration("灌溉要求与农学红线",List.of("operations","agronomist"),
                    String.join("；",agro.safety().reasons()),agro.safety().alternative()));
        if (mode == AgentStrategyMode.COST_SAVER || budget != null && econ.options().stream().anyMatch(o -> !o.withinBudget()))
            conflicts.add(new ConflictArbitration("投入与预算",List.of("operations","economist"),
                    budget == null ? mode.description : "预算上限 " + budget + " 元/亩",
                    "按预算和止损门槛筛选：" + econ.whatIf().recommended().label()));
        return List.copyOf(conflicts);
    }
}
