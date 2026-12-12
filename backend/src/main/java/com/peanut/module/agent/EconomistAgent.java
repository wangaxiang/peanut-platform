package com.peanut.module.agent;

import com.peanut.module.field.PeanutYieldEngine;
import com.peanut.module.field.PeanutYieldEngine.Evaluation;
import com.peanut.module.field.PeanutYieldEngine.WhatIfAction;
import com.peanut.module.field.PeanutYieldService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
class EconomistAgent {
    record Option(String action, String label, BigDecimal coverage, BigDecimal yieldKgPerMu, BigDecimal priceYuanPerKg,
                  BigDecimal savedYuanPerMu, BigDecimal costYuanPerMu, BigDecimal marginalRoi,
                  boolean feasible, boolean withinBudget, String condition, boolean recommended) {
        Option select(boolean selected) {
            return new Option(action,label,coverage,yieldKgPerMu,priceYuanPerKg,savedYuanPerMu,costYuanPerMu,
                    marginalRoi,feasible,withinBudget,condition,selected);
        }
        BigDecimal net() { return savedYuanPerMu.subtract(costYuanPerMu); }
    }
    record WhatIf(Option observe, Option recommended, BigDecimal atRiskYuanPerMu, String calculationBasis) {}
    record Report(WhatIf whatIf, List<Option> options, AgentStep step) {}
    private final PeanutYieldService yields;
    EconomistAgent(PeanutYieldService yields) { this.yields = yields; }

    Report compare(Evaluation base, ScoutAgent.Reading scout, AgronomistAgent.Report agro, AgentStrategyMode mode,
                   BigDecimal budget, boolean matrix, boolean dripAvailable) {
        long start = System.nanoTime();
        var outlook = base.sevenDayOutlook();
        var zero = BigDecimal.ZERO;
        String patrol = scout.untreatedPests() > 0 && "avoid".equals(scout.sprayWindow().status())
                ? "有 " + scout.untreatedPests() + " 条待处理病虫害记录，立即巡田核查，风雨窗口不宜施药，转晴后复核"
                : "持续巡田";
        var idle = new Option("OBSERVE","继续观察",zero,outlook.idleYieldKgPerMu(),base.qualityPricing().effectivePriceYuanPerKg(),
                zero,zero,null,true,true,patrol,false);
        var options = new ArrayList<Option>();
        options.add(idle);
        for (var action : WhatIfAction.values()) {
            boolean feasible;
            int cost;
            String label, condition;
            switch (action) {
                case IRRIGATION_AND_CALCIUM -> {
                    feasible = dripAvailable && !agro.holdIrrigation() && scout.dry(base.growthStage());
                    cost = PeanutYieldEngine.DRIP_COST;
                    label = "精准滴灌补钙"; condition = "墒情确认偏低且未触发灌溉限制";
                }
                case SPRAY_AND_GROWTH_CONTROL -> {
                    boolean control = "window_open".equals(agro.radar().growthControl().status());
                    boolean drainFirst = "rain_wait".equals(agro.radar().growthControl().status());
                    feasible = drainFirst || !"avoid".equals(scout.sprayWindow().status()) && !scout.dry(base.growthStage())
                            && (scout.untreatedPests() > 0 || control && mode != AgentStrategyMode.ECO_GREEN);
                    cost = control || drainFirst ? PeanutYieldEngine.CONTROL_COST : PeanutYieldEngine.PEST_COST;
                    label = drainFirst ? "先清沟排涝，晴窗后复核植保" :
                            mode == AgentStrategyMode.ECO_GREEN ? "晴窗精准生物防治" : "晴窗精准植保或控旺";
                    condition = drainFirst ? "仅排涝可立即安排；测墒和风雨窗口重新通过后才可植保，收益按全程完成估算"
                            : "unknown".equals(scout.sprayWindow().status()) ? "缺少实时风雨预报，施药前请现场核对风速与无雨条件"
                            : "病虫或旺长已确认，非干旱且飞防窗口可用";
                }
                case TIMELY_HARVEST -> {
                    feasible = ("饱果期".equals(base.growthStage()) || "收获期".equals(base.growthStage()))
                            && Set.of("optimal","urgent_before_rain").contains(agro.radar().harvestWindow().status());
                    cost = PeanutYieldEngine.HARVEST_COST;
                    label = "择晴起收与摊晒"; condition = "复核成熟度并安排适收窗口";
                }
                default -> throw new IllegalStateException();
            }
            if (!feasible) continue;
            var simulated = yields.simulate(base.fieldId(),action);
            var yield = simulated.estimatedYieldKgPerMu();
            var price = simulated.qualityPricing().effectivePriceYuanPerKg();
            var gross = yield.multiply(price).subtract(idle.yieldKgPerMu().multiply(idle.priceYuanPerKg()));
            var saved = gross.max(zero).min(outlook.avoidableLossYuanPerMu()).setScale(2,RoundingMode.HALF_UP);
            var amount = BigDecimal.valueOf(cost);
            options.add(new Option(action.name(),label,BigDecimal.ONE,yield,price,saved,amount,
                    saved.divide(amount,2,RoundingMode.HALF_UP),feasible,budget == null || amount.compareTo(budget) <= 0,
                    condition,false));
        }
        // Where only one intervention applies, compare staged coverage at field-average cost.
        var applicable = options.stream().filter(o -> o.feasible() && !o.action().equals("OBSERVE")).toList();
        if (applicable.size() == 1) {
            var full = applicable.getFirst();
            var half = new BigDecimal("0.5");
            var cost = full.costYuanPerMu().multiply(half);
            var avgYield = idle.yieldKgPerMu().add(full.yieldKgPerMu()).multiply(half);
            var avgPrice = avgYield.signum() == 0 ? idle.priceYuanPerKg() : idle.yieldKgPerMu().multiply(idle.priceYuanPerKg())
                    .add(full.yieldKgPerMu().multiply(full.priceYuanPerKg())).multiply(half).divide(avgYield,2,RoundingMode.HALF_UP);
            options.add(new Option(full.action(),"半田先行：" + full.label(),half,avgYield,avgPrice,
                    full.savedYuanPerMu().multiply(half),cost,full.marginalRoi(),true,budget == null || cost.compareTo(budget)<=0,
                    "按面积线性估算，全田亩均值；先现场确认目标半区。" + full.condition(),false));
        }
        if (matrix && applicable.isEmpty()) {
            // These read-only alternatives have no intervention cost or modelled yield effect.
            options.add(review("REVIEW_FIELD","复核现有遥感与墒情记录",idle));
            options.add(review("REVIEW_WEATHER","复核预报并推迟作业决策",idle));
        }
        var selected = choose(options,mode);
        var ranked = options.stream().filter(Option::feasible).sorted(Comparator.comparing((Option o) -> o != selected)
                        .thenComparing(o -> !o.withinBudget())
                        .thenComparing(Option::net,Comparator.reverseOrder()))
                .map(o -> o.select(o == selected)).limit(4).toList();
        var whatIf = new WhatIf(idle.select(selected == idle),selected.select(true),outlook.avoidableLossYuanPerMu(),
                "方案亩产与价格取动作模拟值。七天止损按方案与观察的亩产值差计算，上限为基线七天可避免损失。边际 ROI 为止损除以新增成本。");
        return new Report(whatIf,matrix ? ranked : List.of(),AgentStep.finish(start,"economist","经营核算专家","七日损益",
                "info","按预算与作业条件推荐：" + selected.label(),whatIf,List.of()));
    }
    private static Option review(String key,String label,Option idle) {
        return new Option(key,label,idle.coverage(),idle.yieldKgPerMu(),idle.priceYuanPerKg(),idle.savedYuanPerMu(),
                idle.costYuanPerMu(),null,true,true,"仅使用已有数据，沿用不干预基线",false);
    }
    static Option choose(List<Option> options, AgentStrategyMode mode) {
        Comparator<Option> order = Comparator.comparing(Option::net).reversed();
        if (mode == AgentStrategyMode.COST_SAVER) {
            boolean highReturn = options.stream().anyMatch(o -> o.feasible() && o.withinBudget()
                    && o.coverage().compareTo(BigDecimal.ONE) == 0 && o.marginalRoi() != null
                    && o.marginalRoi().compareTo(BigDecimal.valueOf(6)) >= 0
                    && o.savedYuanPerMu().compareTo(BigDecimal.valueOf(45)) >= 0);
            if (!highReturn) order = Comparator.comparing(Option::costYuanPerMu).thenComparing(order);
        }
        if (mode == AgentStrategyMode.ECO_GREEN) order = Comparator.comparing((Option o) -> o.action().equals("SPRAY_AND_GROWTH_CONTROL"))
                .thenComparing(order);
        return options.stream().filter(o -> o.feasible() && o.withinBudget() && o.net().signum() > 0)
                .filter(o -> mode != AgentStrategyMode.COST_SAVER || o.marginalRoi().compareTo(new BigDecimal("3.5")) >= 0
                        && o.savedYuanPerMu().compareTo(o.costYuanPerMu().multiply(new BigDecimal("3.5"))) >= 0
                        && o.savedYuanPerMu().compareTo(BigDecimal.valueOf(45)) >= 0)
                .min(order).orElse(options.getFirst());
    }
}
