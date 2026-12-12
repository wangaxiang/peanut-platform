package com.peanut.module.field;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Peanut-SCYR v2: 花生多因子长势评价与动态估产纯函数内核。
 *
 * 五大核心机制：
 * 1. 分生育期产量构成三要素不可逆递推（出苗苗期 C1 → 花针期 C2 → 结荚期 C3 → 饱果收获期 C4）；
 * 2. 花生复合逆境非线性耦合项（花针干热缺水 VPD×FC、结荚阴雨郁闭病害放大、饱果先旱后涝裂果霉变）；
 * 3. 驱动–观测 1D 卡尔曼式遥感状态同化（解决 NDVI 与环境重复扣分，并反推未观测隐性胁迫）；
 * 4. 干果重量 × 动态分级收购价双轨收益模型 + 随生育期收敛的置信区间漏斗；
 * 5. 反事实管理归因 + 未来 7 天止损预测与单次农艺动作边际 ROI（直接供阶段三 Agri-Agent 调用）。
 */
public final class PeanutYieldEngine {
    public record ZoneInput(String zoneName, double areaMu, Double meanNdvi, int pestHits) {}

    public record Input(
            long fieldId,
            String fieldName,
            double areaMu,
            String soilType,
            String variety,
            int cycleDays,
            String growthStage,
            Long daysAfterSow,
            double potentialYieldKgPerMu,
            double basePriceYuanPerKg,
            double calibrationFactor,
            int calibrationCount,
            Double lastActualYieldKgPerMu,
            Double lastErrorPct,
            Double relativeFcPct,
            boolean moistureTrusted,
            boolean moistureSimulated,
            Double soilTempC,
            boolean soilTempTrusted,
            Double airTempC,
            Double humidityPct,
            List<FieldWeather.Day> forecastDays,
            Double ndviMean,
            Double ndviGreenPct,
            Double ndviYellowPct,
            Double ndviRedPct,
            Integer ndviAgeDays,
            boolean ndviSimulated,
            List<ZoneInput> zones,
            int pendingHighPests,
            int pendingMediumPests,
            int pendingLowPests,
            int treatedPests,
            boolean hasFoliarDisease,
            boolean hasSoilDisease,
            boolean hasCalciumApplied,
            boolean hasGrowthControl,
            int irrigationCount,
            int rainSkipCount,
            int precisionOpCount,
            int aflatoxinScore,
            String aflatoxinLevel,
            String growthControlStatus,
            boolean scenarioActive,
            String scenarioCode,
            String scenarioName) {}

    public record StageScore(
            String code,
            String name,
            String role,
            String status,
            int score,
            BigDecimal factor,
            String summary) {}

    public record FactorImpact(
            String key,
            String label,
            String category,
            BigDecimal deltaKgPerMu,
            BigDecimal deltaYuanPerMu,
            String tone,
            String detail) {}

    public record Assimilation(
            boolean applied,
            BigDecimal priorIndex,
            BigDecimal observedNdviIndex,
            BigDecimal gainAlpha,
            BigDecimal residual,
            BigDecimal posteriorIndex,
            boolean hiddenStressDetected,
            String summary) {}

    public record QualityPricing(
            BigDecimal basePriceYuanPerKg,
            BigDecimal effectivePriceYuanPerKg,
            BigDecimal podFillFactor,
            BigDecimal aflatoxinFactor,
            BigDecimal qualityLossYuanPerMu,
            String gradeLabel,
            String summary) {}

    public record SpatialSummary(
            boolean available,
            int zoneCount,
            Integer uniformityScore,
            String lowestZoneName,
            BigDecimal lowestZoneYieldKgPerMu,
            BigDecimal highestZoneYieldKgPerMu,
            BigDecimal spatialGapKgPerMu,
            String summary) {}

    public record SevenDayOutlook(
            BigDecimal idleYieldKgPerMu,
            BigDecimal avoidableLossKgPerMu,
            BigDecimal avoidableLossYuanPerMu,
            String actionTitle,
            String actionSummary,
            BigDecimal estimatedActionCostYuanPerMu,
            BigDecimal expectedSavedYuanPerMu,
            BigDecimal marginalRoi,
            String ctaLabel,
            String ctaRoute) {}

    public record CalibrationState(
            int count,
            BigDecimal factor,
            BigDecimal effectivePotentialKgPerMu,
            BigDecimal lastActualYieldKgPerMu,
            BigDecimal lastErrorPct) {}

    public record Evaluation(
            long fieldId,
            String fieldName,
            String growthStage,
            Long daysAfterSow,
            int cycleDays,
            String soilProfile,
            int healthScore,
            String healthGrade,
            String healthLabel,
            BigDecimal potentialYieldKgPerMu,
            BigDecimal estimatedYieldKgPerMu,
            BigDecimal yieldLowKgPerMu,
            BigDecimal yieldHighKgPerMu,
            BigDecimal uncertaintyPct,
            String confidenceLevel,
            int observedSignals,
            int totalSignals,
            BigDecimal dynamicRevenuePerMu,
            BigDecimal staticRevenuePerMu,
            BigDecimal recoveredKgPerMu,
            BigDecimal recoveredYuanPerMu,
            boolean hasSimulatedData,
            boolean scenarioActive,
            String scenarioName,
            String headline,
            List<StageScore> stages,
            List<FactorImpact> attributions,
            List<String> compoundCouplings,
            Assimilation assimilation,
            QualityPricing qualityPricing,
            SpatialSummary spatial,
            SevenDayOutlook sevenDayOutlook,
            CalibrationState calibration,
            List<String> dataBadges) {}

    public enum WhatIfAction {
        IRRIGATION_AND_CALCIUM,
        SPRAY_AND_GROWTH_CONTROL,
        TIMELY_HARVEST
    }

    public static final int DRIP_WATER_M3_PER_MU = 15;
    public static final int DRIP_COST = 36;
    public static final int CONTROL_COST = 42;
    public static final int PEST_COST = 32;
    public static final int HARVEST_COST = 45;

    private PeanutYieldEngine() {}

    public static Evaluation evaluate(Input in) {
        int cycle = in.cycleDays() > 0 ? in.cycleDays() : 125;
        double calFactor = clamp(in.calibrationFactor() > 0 ? in.calibrationFactor() : 1.0, 0.80, 1.20);
        double effectivePotential = Math.max(10.0, in.potentialYieldKgPerMu() * calFactor);
        double basePrice = Math.max(0.0, in.basePriceYuanPerKg());
        int currentPhase = phaseIndex(in.growthStage());
        double progress = computeProgress(in.daysAfterSow(), cycle, in.growthStage());

        SoilMultipliers soil = soilMultipliers(in.soilType());
        double fcVal = in.relativeFcPct() != null ? in.relativeFcPct() : Double.NaN;
        boolean hasMoisture = Double.isFinite(fcVal) && (in.moistureTrusted() || in.moistureSimulated() || in.scenarioActive());
        boolean hasSoilTemp = in.soilTempC() != null && (in.soilTempTrusted() || in.moistureSimulated() || in.scenarioActive());
        boolean hasWeather = in.airTempC() != null || (in.forecastDays() != null && !in.forecastDays().isEmpty());
        boolean hasNdvi = in.ndviMean() != null && Double.isFinite(in.ndviMean()) && in.ndviMean() > 0;
        boolean hasPestOrMgmt = (in.pendingHighPests() + in.pendingMediumPests() + in.pendingLowPests() + in.treatedPests()
                + in.irrigationCount() + in.precisionOpCount()) > 0 || in.hasCalciumApplied() || in.hasGrowthControl();

        int observedSignals = (hasMoisture ? 1 : 0) + (hasSoilTemp || hasWeather ? 1 : 0)
                + (hasNdvi ? 1 : 0) + (hasPestOrMgmt ? 1 : 0) + (in.daysAfterSow() != null && in.daysAfterSow() >= 0 ? 1 : 0);

        // 1. 土壤-水分、温热、病虫害与农艺基础计算
        double waterPenalty = 0.0;
        String waterDetail = "当前墒情处于本生育期适宜区间";
        boolean droughtNow = false;
        boolean wetNow = false;
        if (hasMoisture) {
            var range = Agronomy.moistureRange(in.growthStage());
            double ky = stageWaterKy(currentPhase);
            if (fcVal < range.min()) {
                droughtNow = true;
                double deficitRatio = clamp((range.min() - fcVal) / Math.max(20.0, range.min()), 0.0, 0.85);
                waterPenalty = clamp(deficitRatio * ky * 0.42 * soil.drought(), 0.0, 0.34);
                waterDetail = "墒情 %.1f%% FC 低于适宜下限 %d%% FC（%s · Ky=%.2f）".formatted(fcVal, range.min(), soil.label(), ky);
            } else if (fcVal > range.max()) {
                wetNow = true;
                double excessRatio = clamp((fcVal - range.max()) / Math.max(20.0, 100.0 - range.max()), 0.0, 0.85);
                double wetWeight = currentPhase >= 3 ? 0.44 : (currentPhase == 2 ? 0.34 : 0.22);
                waterPenalty = clamp(excessRatio * wetWeight * soil.wet(), 0.0, 0.30);
                waterDetail = "墒情 %.1f%% FC 高于适宜上限 %d%% FC（%s偏湿风险）".formatted(fcVal, range.max(), soil.label());
            } else {
                waterDetail = "墒情 %.1f%% FC 处于 %d–%d%% FC 适宜区间".formatted(fcVal, range.min(), range.max());
            }
        } else {
            waterDetail = "暂无有效墒情读数，按中性基准 1.00 计入";
        }

        double thermalPenalty = 0.0;
        String thermalDetail = "温热条件适宜花生生长";
        if (hasSoilTemp && in.soilTempC() < 12.0 && currentPhase <= 0) {
            thermalPenalty = clamp((12.0 - in.soilTempC()) * 0.025, 0.0, 0.14);
            thermalDetail = "根区地温 %.1f °C 低于 12 °C，苗期出苗偏慢".formatted(in.soilTempC());
        } else if (in.airTempC() != null && in.airTempC() < 10.0 && currentPhase <= 0) {
            thermalPenalty = clamp((10.0 - in.airTempC()) * 0.012, 0.0, 0.10);
            thermalDetail = "当前气温 %.1f °C 偏冷，光合积累放缓".formatted(in.airTempC());
        } else if (in.airTempC() != null && in.airTempC() >= 33.0 && currentPhase >= 1) {
            thermalPenalty = clamp((in.airTempC() - 32.0) * 0.018, 0.0, 0.12);
            thermalDetail = "高温 %.1f °C 超过花针/饱果最适上限".formatted(in.airTempC());
        } else if (hasSoilTemp && in.soilTempC() >= 30.0 && currentPhase >= 3) {
            thermalPenalty = clamp((in.soilTempC() - 29.0) * 0.02, 0.0, 0.10);
            thermalDetail = "饱果期地温 %.1f °C 偏高，易逼熟减粒重".formatted(in.soilTempC());
        }

        // 病虫害净损失（未处置按风险等级累进，已处置仅留少量残留损伤，且计入挽回贡献）
        double rawPendingScore = in.pendingHighPests() * 0.048 + in.pendingMediumPests() * 0.024 + in.pendingLowPests() * 0.010;
        double stageElasticity = currentPhase == 0 ? 0.65 : 1.0; // 苗期具备一定补偿弹性
        double pestPenalty = clamp(1.0 - Math.exp(-rawPendingScore * stageElasticity), 0.0, 0.24);
        double treatedResidual = clamp(in.treatedPests() * 0.006, 0.0, 0.03);
        double totalPestPenalty = clamp(pestPenalty + treatedResidual, 0.0, 0.26);
        double pestRecovery = clamp(in.treatedPests() * 0.022, 0.0, 0.08);

        // 花生专属农艺项（花针补钙 + 结荚控旺倒 U 型曲线 + 精准水肥节水稳产）
        double calciumDelta = 0.0;
        if (currentPhase >= 1) {
            if (in.hasCalciumApplied()) calciumDelta = +0.02;
            else calciumDelta = currentPhase == 1 && droughtNow ? -0.055 : -0.025;
        }
        double lodgingPenalty = 0.0;
        boolean overgrowthSignal = currentPhase == 2 && !in.hasGrowthControl()
                && ((hasNdvi && in.ndviMean() >= 0.80) || (in.ndviGreenPct() != null && in.ndviGreenPct() >= 88.0))
                && (wetNow || forecastRainMm(in.forecastDays(), 4) >= 18.0);
        if (overgrowthSignal) {
            lodgingPenalty = 0.068;
        } else if (currentPhase >= 2 && in.hasGrowthControl()) {
            lodgingPenalty = -0.02; // 适时化控正向增产贡献
        }
        double precisionMgmtBonus = clamp(
                (in.irrigationCount() > 0 ? 0.018 : 0.0)
                        + (in.rainSkipCount() > 0 ? 0.010 : 0.0)
                        + (in.precisionOpCount() > 0 ? 0.015 : 0.0),
                0.0, 0.045);

        // 2. 复合逆境非线性耦合项 Φ_couple
        double couplingPenalty = 0.0;
        var couplings = new ArrayList<String>();
        double vpdKpa = computeVpdKpa(in.airTempC(), in.humidityPct());
        double rain7d = forecastRainMm(in.forecastDays(), 7);
        double rain4d = forecastRainMm(in.forecastDays(), 4);

        if (currentPhase == 1 && droughtNow && vpdKpa >= 1.9) {
            double c = clamp(0.035 + (vpdKpa - 1.9) * 0.02, 0.035, 0.075);
            couplingPenalty += c;
            couplings.add("花针干热风 × 低墒情耦合（VPD %.2f kPa + %.1f%% FC），果针入土受阻风险放大".formatted(vpdKpa, fcVal));
        }
        if (currentPhase == 2
                && ((in.humidityPct() != null && in.humidityPct() >= 80.0) || rain4d >= 18.0)
                && ((hasNdvi && in.ndviMean() >= 0.78) || (in.ndviGreenPct() != null && in.ndviGreenPct() >= 85.0))
                && (in.hasFoliarDisease() || in.pendingHighPests() + in.pendingMediumPests() > 0)) {
            double c = 0.052;
            couplingPenalty += c;
            couplings.add("结荚连雨郁闭 × 叶部病害暴发放大（高湿 + 高郁闭度加速叶斑/锈病扩展）");
        }
        if (currentPhase >= 3 && hasMoisture && fcVal < 48.0 && rain7d >= 20.0) {
            double c = 0.045;
            couplingPenalty += c;
            couplings.add("饱果先旱后涝耦合（当前 %.1f%% FC + 预报降雨 %.0f mm），裂果与黄曲霉侵入风险叠加".formatted(fcVal, rain7d));
        }
        couplingPenalty = clamp(couplingPenalty, 0.0, 0.14);

        // 3. 四阶段产量构成递推 (C1 立苗 / C2 花针成荚 / C3 结荚源库 / C4 饱果灌浆)
        double c1 = 1.0, c2 = 1.0, c3 = 1.0, c4 = 1.0;
        if (currentPhase == 0) {
            c1 = clamp(1.0 - waterPenalty - thermalPenalty - totalPestPenalty + precisionMgmtBonus, 0.65, 1.05);
        } else if (currentPhase == 1) {
            c1 = clamp(1.0 - treatedResidual * 0.5 + (in.irrigationCount() > 0 ? 0.01 : 0.0), 0.90, 1.02);
            c2 = clamp(1.0 - waterPenalty - thermalPenalty - totalPestPenalty * 0.8 + calciumDelta - couplingPenalty * 0.9 + precisionMgmtBonus, 0.58, 1.05);
        } else if (currentPhase == 2) {
            c1 = 0.98;
            c2 = clamp(1.0 + calciumDelta * 0.6 - treatedResidual * 0.5, 0.90, 1.03);
            c3 = clamp(1.0 - waterPenalty - thermalPenalty - totalPestPenalty - lodgingPenalty - couplingPenalty + precisionMgmtBonus, 0.58, 1.05);
        } else if (currentPhase >= 3) {
            c1 = 0.98;
            c2 = clamp(1.0 + calciumDelta * 0.5, 0.92, 1.03);
            c3 = clamp(1.0 - totalPestPenalty * 0.6 - Math.max(0.0, lodgingPenalty) * 0.5, 0.82, 1.03);
            c4 = clamp(1.0 - waterPenalty - thermalPenalty - totalPestPenalty * 0.4 - couplingPenalty + precisionMgmtBonus, 0.62, 1.04);
        }

        double priorFactor = clamp(c1 * c2 * c3 * c4, 0.45, 1.08);

        // 4. 驱动–观测 1D 卡尔曼式遥感状态同化（杜绝重复扣分 + 隐性胁迫诊断）
        Assimilation assimilation = assimilateCanopy(priorFactor, currentPhase, hasNdvi, in.ndviMean(),
                in.ndviYellowPct(), in.ndviRedPct(), in.ndviAgeDays(), observedSignals, overgrowthSignal);
        double posteriorFactor = assimilation.applied() ? assimilation.posteriorIndex().doubleValue() : priorFactor;
        posteriorFactor = clamp(posteriorFactor, 0.45, 1.08);

        // 5. 空间分区估产与产势均衡度
        SpatialSummary spatial = evaluateSpatial(effectivePotential, posteriorFactor, in.zones());
        double finalYield = spatial.available()
                ? clamp(effectivePotential * posteriorFactor * 0.5 + areaWeightedZoneYield(effectivePotential, posteriorFactor, in.zones()) * 0.5,
                        effectivePotential * 0.42, effectivePotential * 1.10)
                : effectivePotential * posteriorFactor;

        // 6. 干果重量 × 动态分级收购价双轨品质模型
        QualityPricing pricing = evaluateQualityPricing(basePrice, currentPhase, in.hasCalciumApplied(),
                droughtNow, in.aflatoxinScore(), in.aflatoxinLevel(), rain7d, finalYield);

        // 7. 随生育期收敛的产量置信漏斗
        double completeness = observedSignals / 5.0;
        double halfWidthPct = clamp(0.032 + (1.0 - progress) * 0.068 + (1.0 - completeness) * 0.045, 0.035, 0.14);
        double yieldLow = Math.max(0.0, finalYield * (1.0 - halfWidthPct));
        double yieldHigh = finalYield * (1.0 + halfWidthPct);
        String confidenceLevel = halfWidthPct <= 0.055 ? "高置信 · 临收锁定"
                : halfWidthPct <= 0.09 ? "中等置信 · 动态追踪" : "早期基准 · 随生育期收敛";

        // 8. 反事实管理挽回贡献
        double mgmtSavedFactor = clamp(pestRecovery + Math.max(0.0, calciumDelta) + Math.max(0.0, -lodgingPenalty) + precisionMgmtBonus, 0.0, 0.14);
        double recoveredKg = effectivePotential * mgmtSavedFactor;
        double recoveredYuan = recoveredKg * pricing.effectivePriceYuanPerKg().doubleValue();

        // 9. 未来 7 天止损预测与单次农艺动作边际 ROI
        SevenDayOutlook outlook = evaluateSevenDayOutlook(in, currentPhase, finalYield, effectivePotential,
                pricing, droughtNow, wetNow, overgrowthSignal, rain4d, rain7d, vpdKpa);

        // 10. 综合长势评分与阶段明细（产量损折 + 品质降等双轨映射，确保轻重逆境清晰分级）
        double yieldScore = clamp(100.0 - Math.max(0.0, 1.0 - posteriorFactor) * 145.0, 22.0, 99.0);
        double qualityFactor = pricing.podFillFactor().doubleValue() * pricing.aflatoxinFactor().doubleValue();
        double qualityPenaltyPts = Math.max(0.0, 1.0 - qualityFactor) * 115.0;
        int healthScore = (int) Math.round(clamp(yieldScore - qualityPenaltyPts, 20.0, 99.0));
        String healthGrade = healthScore >= 88 ? "A" : healthScore >= 75 ? "B" : healthScore >= 60 ? "C" : "D";
        String healthLabel = switch (healthGrade) {
            case "A" -> "长势优良";
            case "B" -> "长势良好";
            case "C" -> "轻中度胁迫";
            default -> "高风险预警";
        };

        var stages = buildStages(currentPhase, in.growthStage(), c1, c2, c3, c4, waterDetail, thermalDetail,
                in.hasCalciumApplied(), overgrowthSignal, in.hasGrowthControl(), pricing);

        var attributions = buildAttributions(effectivePotential, pricing.effectivePriceYuanPerKg().doubleValue(),
                waterPenalty, thermalPenalty, totalPestPenalty, calciumDelta, lodgingPenalty, couplingPenalty,
                assimilation, pricing, recoveredKg, waterDetail, thermalDetail, in);

        double dynamicRev = finalYield * pricing.effectivePriceYuanPerKg().doubleValue();
        double staticRev = in.potentialYieldKgPerMu() * basePrice;

        String headline = buildHeadline(healthGrade, finalYield, effectivePotential, pricing, assimilation, outlook);

        var badges = new ArrayList<String>();
        if (in.scenarioActive()) badges.add("演练情景：" + in.scenarioName());
        else if (in.moistureSimulated() || in.ndviSimulated()) badges.add("含模拟传感数据");
        else badges.add("真实监测口径");
        badges.add("土壤先验：" + soil.label());
        badges.add("观测完整度 %d/5".formatted(observedSignals));
        if (in.calibrationCount() > 0) badges.add("已实收校准 %d 次".formatted(in.calibrationCount()));

        return new Evaluation(
                in.fieldId(),
                in.fieldName(),
                in.growthStage() == null ? "未播种" : in.growthStage(),
                in.daysAfterSow(),
                cycle,
                soil.label(),
                healthScore,
                healthGrade,
                healthLabel,
                rd(effectivePotential),
                rd(finalYield),
                rd(yieldLow),
                rd(yieldHigh),
                rd(halfWidthPct * 100.0),
                confidenceLevel,
                observedSignals,
                5,
                rd(dynamicRev),
                rd(staticRev),
                rd(recoveredKg),
                rd(recoveredYuan),
                in.moistureSimulated() || in.ndviSimulated() || in.scenarioActive(),
                in.scenarioActive(),
                in.scenarioName(),
                headline,
                List.copyOf(stages),
                List.copyOf(attributions),
                List.copyOf(couplings),
                assimilation,
                pricing,
                spatial,
                outlook,
                new CalibrationState(
                        in.calibrationCount(),
                        rd(calFactor),
                        rd(effectivePotential),
                        in.lastActualYieldKgPerMu() == null ? null : rd(in.lastActualYieldKgPerMu()),
                        in.lastErrorPct() == null ? null : rd(in.lastErrorPct())),
                List.copyOf(badges));
    }

    /**
     * 阶段三 Agri-Agent 可直接调用的内存 What-If 推演入口（<1 ms）。
     */
    public static Evaluation simulateAction(Input base, WhatIfAction action) {
        Input next = switch (action) {
            case IRRIGATION_AND_CALCIUM -> {
                var range = Agronomy.moistureRange(base.growthStage());
                double targetFc = (range.min() + range.max()) * 0.5;
                yield new Input(
                        base.fieldId(), base.fieldName(), base.areaMu(), base.soilType(), base.variety(), base.cycleDays(),
                        base.growthStage(), base.daysAfterSow(), base.potentialYieldKgPerMu(), base.basePriceYuanPerKg(),
                        base.calibrationFactor(), base.calibrationCount(), base.lastActualYieldKgPerMu(), base.lastErrorPct(),
                        targetFc, true, base.moistureSimulated(), base.soilTempC(), base.soilTempTrusted(),
                        base.airTempC(), base.humidityPct(), base.forecastDays(),
                        base.ndviMean(), base.ndviGreenPct(), base.ndviYellowPct(), base.ndviRedPct(),
                        base.ndviAgeDays(), base.ndviSimulated(), base.zones(),
                        base.pendingHighPests(), base.pendingMediumPests(), base.pendingLowPests(), base.treatedPests(),
                        base.hasFoliarDisease(), base.hasSoilDisease(), true, base.hasGrowthControl(),
                        base.irrigationCount() + 1, base.rainSkipCount(), base.precisionOpCount() + 1,
                        Math.max(0, base.aflatoxinScore() - 25), base.aflatoxinScore() - 25 >= 60 ? "high" : "medium",
                        base.growthControlStatus(), base.scenarioActive(), base.scenarioCode(), base.scenarioName());
            }
            case SPRAY_AND_GROWTH_CONTROL -> new Input(
                    base.fieldId(), base.fieldName(), base.areaMu(), base.soilType(), base.variety(), base.cycleDays(),
                    base.growthStage(), base.daysAfterSow(), base.potentialYieldKgPerMu(), base.basePriceYuanPerKg(),
                    base.calibrationFactor(), base.calibrationCount(), base.lastActualYieldKgPerMu(), base.lastErrorPct(),
                    base.relativeFcPct(), base.moistureTrusted(), base.moistureSimulated(), base.soilTempC(), base.soilTempTrusted(),
                    base.airTempC(), base.humidityPct(), base.forecastDays(),
                    base.ndviMean(), base.ndviGreenPct(), base.ndviYellowPct(), base.ndviRedPct(),
                    base.ndviAgeDays(), base.ndviSimulated(), base.zones(),
                    0, 0, 0, base.treatedPests() + base.pendingHighPests() + base.pendingMediumPests() + base.pendingLowPests(),
                    false, base.hasSoilDisease(), base.hasCalciumApplied(), true,
                    base.irrigationCount(), base.rainSkipCount(), base.precisionOpCount() + 1,
                    base.aflatoxinScore(), base.aflatoxinLevel(), "applied",
                    base.scenarioActive(), base.scenarioCode(), base.scenarioName());
            case TIMELY_HARVEST -> new Input(
                    base.fieldId(), base.fieldName(), base.areaMu(), base.soilType(), base.variety(), base.cycleDays(),
                    base.growthStage(), base.daysAfterSow(), base.potentialYieldKgPerMu(), base.basePriceYuanPerKg(),
                    base.calibrationFactor(), base.calibrationCount(), base.lastActualYieldKgPerMu(), base.lastErrorPct(),
                    54.0, true, base.moistureSimulated(), 25.0, true,
                    base.airTempC(), base.humidityPct(), List.of(),
                    base.ndviMean(), base.ndviGreenPct(), base.ndviYellowPct(), base.ndviRedPct(),
                    base.ndviAgeDays(), base.ndviSimulated(), base.zones(),
                    base.pendingHighPests(), base.pendingMediumPests(), base.pendingLowPests(), base.treatedPests(),
                    base.hasFoliarDisease(), base.hasSoilDisease(), base.hasCalciumApplied(), base.hasGrowthControl(),
                    base.irrigationCount(), base.rainSkipCount(), base.precisionOpCount() + 1,
                    15, "low", base.growthControlStatus(),
                    base.scenarioActive(), base.scenarioCode(), base.scenarioName());
        };
        return evaluate(next);
    }

    /**
     * 收后实测在线自校准：带阻尼指数平滑更新本地潜力缩放系数（限制单次漂移防极端异常年拉歪）。
     */
    public static double updatedCalibrationFactor(List<Double> actualToPredictedRatios) {
        double factor = 1.0;
        for (double ratio : actualToPredictedRatios) {
            double clipped = clamp(ratio, 0.72, 1.28);
            factor = 0.65 * factor + 0.35 * (factor * clipped);
        }
        return clamp(factor, 0.80, 1.20);
    }

    private static Assimilation assimilateCanopy(
            double priorFactor, int phase, boolean hasNdvi, Double ndviMean, Double yellowPct, Double redPct,
            Integer ageDays, int observedSignals, boolean overgrowthSignal) {
        if (!hasNdvi) {
            return new Assimilation(false, rd(priorFactor), null, rd(0.0), rd(0.0), rd(priorFactor), false,
                    "近期无无人机 NDVI 巡田影像，保持环境机理先验评估（飞防后自动激活遥感状态同化）。");
        }
        double ideal = switch (phase) {
            case 0 -> 0.48;
            case 1 -> 0.72;
            case 2 -> 0.76;
            default -> 0.66;
        };
        double obsIndex;
        if (phase == 2 && (ndviMean > 0.80 || overgrowthSignal)) {
            // 结荚期倒 U 型冠层响应：超高 NDVI / 郁闭对应旺长倒伏倾向，不虚高上拉
            obsIndex = clamp(0.84 - Math.max(0.0, ndviMean - 0.78) * 1.6, 0.68, 0.84);
        } else {
            obsIndex = clamp(ndviMean / ideal, 0.45, 1.04);
        }
        if (yellowPct != null && yellowPct > 10.0) {
            obsIndex = clamp(obsIndex - (yellowPct - 10.0) * 0.0032, 0.45, 1.04);
        }
        if (redPct != null && redPct > 5.0) {
            obsIndex = clamp(obsIndex - (redPct - 5.0) * 0.0065, 0.42, 1.04);
        }
        int age = ageDays == null ? 0 : Math.max(0, ageDays);
        double freshness = Math.exp(-age / 12.0);
        double priorVar = observedSignals <= 2 ? 0.14 : 0.09;
        double obsVar = 0.14 / Math.max(0.25, freshness);
        double alpha = clamp(priorVar / (priorVar + obsVar), 0.10, 0.42);
        double residual = obsIndex - priorFactor;
        double posterior = clamp(priorFactor + alpha * residual, 0.45, 1.08);
        boolean hiddenStress = residual <= -0.10;
        String summary;
        if (hiddenStress) {
            summary = "无人机冠层观测（NDVI %.2f）显著低于环境先验（残差 %.2f），疑似存在未观测局部胁迫（如地下蛴螬、局部脱肥或滴灌支管堵塞），建议复查胁迫红区。"
                    .formatted(ndviMean, residual);
        } else if (Math.abs(residual) <= 0.05) {
            summary = "遥感冠层（NDVI %.2f）与环境机理高度一致（残差 %+.2f），同化融合未触发重复扣分。".formatted(ndviMean, residual);
        } else if (residual > 0.05) {
            summary = "无人机冠层长势（NDVI %.2f）优于环境先验（残差 %+.2f），已按增益 α=%.2f 适度上修估产。".formatted(ndviMean, residual, alpha);
        } else {
            summary = "无人机冠层（NDVI %.2f）略弱于环境先验（残差 %.2f），已按增益 α=%.2f 平滑下修估产。".formatted(ndviMean, residual, alpha);
        }
        return new Assimilation(true, rd(priorFactor), rd(obsIndex), rd(alpha), rd(residual), rd(posterior), hiddenStress, summary);
    }

    private static QualityPricing evaluateQualityPricing(
            double basePrice, int phase, boolean hasCalcium, boolean droughtNow,
            int aflatoxinScore, String aflatoxinLevel, double rain7d, double finalYield) {
        double podFill = 1.0;
        if (phase >= 1) {
            if (hasCalcium) podFill = 1.02;
            else if (phase == 1 && droughtNow) podFill = 0.95;
            else if (phase >= 3) podFill = 0.97;
        }
        double afla = 1.0;
        if (phase >= 3) {
            if (aflatoxinScore >= 80 || ("high".equals(aflatoxinLevel) && rain7d >= 20.0)) afla = 0.85;
            else if (aflatoxinScore >= 60 || "high".equals(aflatoxinLevel)) afla = 0.90;
            else if (aflatoxinScore >= 28 || "medium".equals(aflatoxinLevel)) afla = 0.96;
        }
        double effPrice = basePrice * podFill * afla;
        double qualityLoss = Math.max(0.0, finalYield * (basePrice - effPrice));
        String grade = afla < 0.92 ? "降等预警（防霉优先）" : podFill >= 1.01 ? "一级商品果预期" : podFill < 0.96 ? "空壳偏多风险" : "标准商品果预期";
        String summary = afla < 0.92
                ? "饱果后期黄曲霉与降雨风险偏高，若延误抢收收购价预计折损至 ¥%.2f/kg（约 -¥%.0f/亩）".formatted(effPrice, qualityLoss)
                : podFill < 0.96
                ? "花针期干旱叠加未补钙，空壳秕果率上升，商品果分级价预计略降至 ¥%.2f/kg".formatted(effPrice)
                : podFill > 1.0
                ? "已补钙且品控风险低，饱果率与出仁率向好，预计享受一级果溢价 ¥%.2f/kg".formatted(effPrice)
                : "当前品质安全与饱果率正常，按基准收购价 ¥%.2f/kg 核算".formatted(effPrice);
        return new QualityPricing(rd(basePrice), rd(effPrice), rd(podFill), rd(afla), rd(qualityLoss), grade, summary);
    }

    private static SpatialSummary evaluateSpatial(double potential, double fieldFactor, List<ZoneInput> zones) {
        if (zones == null || zones.size() < 2) {
            return new SpatialSummary(false, zones == null ? 0 : zones.size(), null, null, null, null, null,
                    "生成变量处方分区或无人机航拍分区后，可解锁田块空间产势均衡度与低产短板区定位。");
        }
        boolean hasSignal = zones.stream().anyMatch(z -> (z.meanNdvi() != null && Double.isFinite(z.meanNdvi()) && z.meanNdvi() > 0) || z.pestHits() > 0);
        if (!hasSignal) {
            return new SpatialSummary(false, zones.size(), null, null, null, null, null,
                    "已读取 %d 个处方管理网格，当前缺少分区 NDVI 或定位病虫观测（完成无人机飞防后自动解锁空间产势均衡度与短板区定位）。".formatted(zones.size()));
        }
        double minY = Double.MAX_VALUE, maxY = Double.MIN_VALUE;
        String minName = zones.getFirst().zoneName();
        double sumArea = 0, weightedSum = 0;
        var ys = new ArrayList<Double>();
        for (var z : zones) {
            double yz = zoneYield(potential, fieldFactor, z);
            double a = Math.max(0.1, z.areaMu());
            sumArea += a;
            weightedSum += a * yz;
            ys.add(yz);
            if (yz < minY) { minY = yz; minName = z.zoneName(); }
            if (yz > maxY) { maxY = yz; }
        }
        double mean = weightedSum / Math.max(0.1, sumArea);
        double variance = ys.stream().mapToDouble(v -> (v - mean) * (v - mean)).average().orElse(0.0);
        double cv = mean > 0 ? Math.sqrt(variance) / mean : 0.0;
        int uniformity = (int) Math.round(clamp((1.0 - cv * 3.0) * 100.0, 40.0, 99.0));
        double gap = Math.max(0.0, maxY - minY);
        String summary = "已按 %d 个管理分区核算空间产势：均衡度 %d 分，短板区「%s」估产 %.1f kg/亩（与高产区相差 %.1f kg/亩）。"
                .formatted(zones.size(), uniformity, minName, minY, gap);
        return new SpatialSummary(true, zones.size(), uniformity, minName, rd(minY), rd(maxY), rd(gap), summary);
    }

    private static double areaWeightedZoneYield(double potential, double fieldFactor, List<ZoneInput> zones) {
        double sumArea = 0, weightedSum = 0;
        for (var z : zones) {
            double a = Math.max(0.1, z.areaMu());
            sumArea += a;
            weightedSum += a * zoneYield(potential, fieldFactor, z);
        }
        return sumArea > 0 ? weightedSum / sumArea : potential * fieldFactor;
    }

    private static double zoneYield(double potential, double fieldFactor, ZoneInput z) {
        double local = 1.0;
        if (z.meanNdvi() != null && Double.isFinite(z.meanNdvi()) && z.meanNdvi() > 0) {
            local *= clamp(0.84 + (z.meanNdvi() - 0.55) * 0.55, 0.78, 1.12);
        }
        if (z.pestHits() > 0) {
            local *= clamp(1.0 - z.pestHits() * 0.035, 0.80, 1.0);
        }
        return clamp(potential * fieldFactor * local, potential * 0.35, potential * 1.15);
    }

    private static SevenDayOutlook evaluateSevenDayOutlook(
            Input in, int phase, double currentYield, double potential, QualityPricing pricing,
            boolean droughtNow, boolean wetNow, boolean overgrowth, double rain4d, double rain7d, double vpd) {
        String fieldParam = "fieldId=" + in.fieldId();
        // 情景 1：饱果/收获期黄曲霉高危抢收
        if (phase >= 3 && (in.aflatoxinScore() >= 60 || (droughtNow && rain7d >= 20.0))) {
            double extraLossKg = clamp(potential * 0.045, 8.0, 22.0);
            double idleYield = Math.max(0.0, currentYield - extraLossKg);
            double qualitySave = Math.max(pricing.qualityLossYuanPerMu().doubleValue(), currentYield * in.basePriceYuanPerKg() * 0.08);
            double totalAvoidableYuan = extraLossKg * in.basePriceYuanPerKg() + qualitySave;
            double actionCost = HARVEST_COST;
            double savedYuan = totalAvoidableYuan * 0.85;
            return new SevenDayOutlook(
                    rd(idleYield), rd(extraLossKg), rd(totalAvoidableYuan),
                    "抢在降雨前择晴起收与干燥",
                    "未来 7 天强降雨叠加高地温将加剧裂果和黄曲霉降等，提前安排起收与摊晒可显著保住一级果收益。",
                    rd(actionCost), rd(savedYuan), rd(savedYuan / actionCost),
                    "查看农艺雷达", "#/fields?" + fieldParam);
        }
        // 情景 2：花针期干旱缺钙
        if (droughtNow && (phase == 1 || rain4d < 5.0)) {
            double extraLossRate = phase == 1 ? (vpd >= 1.9 ? 0.095 : 0.068) : 0.045;
            double extraLossKg = potential * extraLossRate;
            double idleYield = Math.max(0.0, currentYield - extraLossKg);
            double totalAvoidableYuan = extraLossKg * pricing.effectivePriceYuanPerKg().doubleValue()
                    + (phase == 1 && !in.hasCalciumApplied() ? currentYield * in.basePriceYuanPerKg() * 0.03 : 0.0);
            double actionCost = DRIP_COST;
            double savedYuan = totalAvoidableYuan * 0.84;
            return new SevenDayOutlook(
                    rd(idleYield), rd(extraLossKg), rd(totalAvoidableYuan),
                    phase == 1 && !in.hasCalciumApplied() ? "优先滴灌补墒并叶面/滴灌补钙" : "优先滴灌补墒缓解旱情",
                    "未来 4 天无有效降水，放任将导致果针下扎受阻与空壳率抬升；立即少量高频滴灌收益极高。",
                    rd(actionCost), rd(savedYuan), rd(savedYuan / actionCost),
                    "前往水肥一体控制", "#/operations?tab=irrigation&" + fieldParam);
        }
        // 情景 3：结荚期连雨旺长 + 叶斑病并发
        if (overgrowth || (phase == 2 && wetNow && rain4d >= 15.0)) {
            double extraLossKg = potential * 0.075;
            double idleYield = Math.max(0.0, currentYield - extraLossKg);
            double totalAvoidableYuan = extraLossKg * pricing.effectivePriceYuanPerKg().doubleValue();
            double actionCost = CONTROL_COST;
            double savedYuan = totalAvoidableYuan * 0.80;
            return new SevenDayOutlook(
                    rd(idleYield), rd(extraLossKg), rd(totalAvoidableYuan),
                    "先清沟排涝，抢晴窗控旺防叶斑",
                    "未来连续降雨叠加冠层过旺极易引发倒伏和叶斑暴发，建议趁降雨间隙执行变量施药与化控。",
                    rd(actionCost), rd(savedYuan), rd(savedYuan / actionCost),
                    "前往变量处方工作室", "#/operations?tab=studio&" + fieldParam);
        }
        // 情景 4：存在待处置病虫害
        int pendingTotal = in.pendingHighPests() + in.pendingMediumPests() + in.pendingLowPests();
        if (pendingTotal > 0) {
            double extraLossRate = clamp(in.pendingHighPests() * 0.025 + in.pendingMediumPests() * 0.014 + in.pendingLowPests() * 0.005, 0.015, 0.085);
            double extraLossKg = potential * extraLossRate;
            double idleYield = Math.max(0.0, currentYield - extraLossKg);
            double totalAvoidableYuan = extraLossKg * pricing.effectivePriceYuanPerKg().doubleValue();
            double actionCost = PEST_COST;
            double savedYuan = totalAvoidableYuan * 0.82;
            return new SevenDayOutlook(
                    rd(idleYield), rd(extraLossKg), rd(totalAvoidableYuan),
                    "复核并精准防治待处置病虫害",
                    "当前共有 %d 条待处置病虫识别记录，若 7 天内未闭环处置，病斑/虫口扩散将持续吞噬有效叶面积。".formatted(pendingTotal),
                    rd(actionCost), rd(savedYuan), rd(savedYuan / actionCost),
                    "前往病虫害防控", "#/pest?" + fieldParam);
        }
        // 情景 5：长势平稳，建议按计划巡田与稳态养护
        return new SevenDayOutlook(
                rd(currentYield), rd(0.0), rd(0.0),
                "田间状态平稳，按周期巡田监测",
                "未来 7 天暂无显著减产逆境叠加，建议保持常规墒情监测与无人机巡田以持续校准长势曲线。",
                rd(0.0), rd(0.0), rd(0.0),
                "查看无人机巡田", "#/patrol/missions?" + fieldParam);
    }

    private static List<StageScore> buildStages(
            int currentPhase, String stageName, double c1, double c2, double c3, double c4,
            String waterDetail, String thermalDetail, boolean hasCalcium, boolean overgrowth,
            boolean hasGrowthControl, QualityPricing pricing) {
        boolean harvested = Agronomy.HARVESTED.equals(stageName);
        double[] fs = {c1, c2, c3, c4};
        String[] codes = {"seedling", "flowering", "pod", "filling"};
        String[] names = {"出苗–苗期", "花针期", "结荚期", "饱果–收获期"};
        String[] roles = {"有效株数与根系基础", "有效花针与成荚库容", "光合源与防旺长均衡", "百果重灌浆与品控安全"};
        var result = new ArrayList<StageScore>();
        for (int i = 0; i < 4; i++) {
            String status = harvested || i < currentPhase ? "completed" : i == currentPhase ? "current" : "upcoming";
            int score = (int) Math.round(clamp(fs[i] * 94.0, 35.0, 99.0));
            String summary;
            if ("upcoming".equals(status)) {
                summary = "尚未进入该阶段，暂按基准 1.00 预估";
            } else if ("completed".equals(status)) {
                summary = i == 1 && !hasCalcium ? "阶段已过（未见补钙记录，略降成荚潜力）" : "历史阶段已锁定";
            } else {
                summary = switch (i) {
                    case 0 -> waterDetail + "；" + thermalDetail;
                    case 1 -> waterDetail + (hasCalcium ? "；已执行补钙保障成荚" : "；建议关注花针期补钙");
                    case 2 -> overgrowth ? "冠层偏旺叠加湿热，存在倒伏与叶斑风险" : (hasGrowthControl ? "已控旺稳住源库平衡；" + waterDetail : waterDetail);
                    default -> pricing.summary();
                };
            }
            result.add(new StageScore(codes[i], names[i], roles[i], status, score, rd(fs[i]), summary));
        }
        return result;
    }

    private static List<FactorImpact> buildAttributions(
            double potential, double effPrice, double waterPenalty, double thermalPenalty, double totalPestPenalty,
            double calciumDelta, double lodgingPenalty, double couplingPenalty, Assimilation assimilation,
            QualityPricing pricing, double recoveredKg, String waterDetail, String thermalDetail, Input in) {
        var list = new ArrayList<FactorImpact>();
        if (waterPenalty > 0.002) {
            double kg = -potential * waterPenalty;
            list.add(new FactorImpact("water", "水分胁迫", "stress", rd(kg), rd(kg * effPrice), "warn", waterDetail));
        }
        if (totalPestPenalty > 0.002) {
            double kg = -potential * totalPestPenalty;
            int pending = in.pendingHighPests() + in.pendingMediumPests() + in.pendingLowPests();
            list.add(new FactorImpact("pest", "病虫害净损", "stress", rd(kg), rd(kg * effPrice),
                    pending > 0 ? "danger" : "neutral",
                    pending > 0 ? "含 %d 条待处置识别记录，及时施药可大幅收窄损失".formatted(pending) : "已闭环处置，仅保留轻微历史叶片损伤"));
        }
        if (thermalPenalty > 0.002) {
            double kg = -potential * thermalPenalty;
            list.add(new FactorImpact("thermal", "温热胁迫", "stress", rd(kg), rd(kg * effPrice), "warn", thermalDetail));
        }
        if (lodgingPenalty > 0.002) {
            double kg = -potential * lodgingPenalty;
            list.add(new FactorImpact("lodging", "旺长倒伏风险", "stress", rd(kg), rd(kg * effPrice), "danger",
                    "结荚期冠层过旺且未化控，生殖生长受抑"));
        }
        if (calciumDelta < -0.002) {
            double kg = potential * calciumDelta;
            list.add(new FactorImpact("calcium", "花针缺钙风险", "stress", rd(kg), rd(kg * effPrice), "warn",
                    "未记录追钙或含钙水肥，易出现空壳秕果"));
        }
        if (couplingPenalty > 0.002) {
            double kg = -potential * couplingPenalty;
            list.add(new FactorImpact("coupling", "复合逆境耦合", "stress", rd(kg), rd(kg * effPrice), "danger",
                    "多因子逆境叠加引发非线性减产放大"));
        }
        if (assimilation.applied() && Math.abs(assimilation.residual().doubleValue()) >= 0.03) {
            double deltaFactor = assimilation.posteriorIndex().doubleValue() - assimilation.priorIndex().doubleValue();
            double kg = potential * deltaFactor;
            list.add(new FactorImpact("canopy", "无人机遥感同化校正", "assimilation", rd(kg), rd(kg * effPrice),
                    assimilation.hiddenStressDetected() ? "danger" : deltaFactor >= 0 ? "good" : "warn",
                    assimilation.summary()));
        }
        if (pricing.qualityLossYuanPerMu().doubleValue() > 1.0) {
            list.add(new FactorImpact("quality", "品质降等折价", "quality", rd(0.0), rd(-pricing.qualityLossYuanPerMu().doubleValue()),
                    "danger", pricing.summary()));
        }
        if (recoveredKg >= 0.5) {
            list.add(new FactorImpact("recovery", "精准管理已挽回", "credit", rd(recoveredKg), rd(recoveredKg * effPrice),
                    "good", "来自及时病虫处置、精准水肥补灌与花生专属农艺干预"));
        }
        if (list.isEmpty()) {
            list.add(new FactorImpact("optimal", "田间状态均衡", "credit", rd(0.0), rd(0.0), "good",
                    "各项环境与农艺指标均处于适宜区间，无显著减产扣分项"));
        }
        return list;
    }

    private static String buildHeadline(
            String grade, double estYield, double potential, QualityPricing pricing, Assimilation assimilation, SevenDayOutlook outlook) {
        if (assimilation.hiddenStressDetected()) {
            return "遥感冠层低于环境预期，建议优先核查局部隐性胁迫；当前估产 %.1f kg/亩。".formatted(estYield);
        }
        if (pricing.aflatoxinFactor().doubleValue() < 0.92) {
            return "饱果后期品控风险显著，除产量外收购价面临折损，建议优先抢收晾晒。";
        }
        if (outlook.avoidableLossYuanPerMu().doubleValue() >= 80.0) {
            return "当前估产 %.1f kg/亩（基准 %.0f），未来 7 天有 ¥%.0f/亩可挽回止损空间（%s）。"
                    .formatted(estYield, potential, outlook.avoidableLossYuanPerMu().doubleValue(), outlook.actionTitle());
        }
        return switch (grade) {
            case "A" -> "长势与田管表现优良，动态估产 %.1f kg/亩，基本兑现品种高产潜力。".formatted(estYield);
            case "B" -> "田间整体长势良好，动态估产 %.1f kg/亩，持续跟进关键农事即可稳产。".formatted(estYield);
            default -> "存在一定逆境胁迫，动态估产 %.1f kg/亩，建议结合下方归因优先补短板。".formatted(estYield);
        };
    }

    private record SoilMultipliers(String label, double drought, double wet) {}

    private static SoilMultipliers soilMultipliers(String soilType) {
        if (soilType == null || soilType.isBlank()) return new SoilMultipliers("壤土（默认）", 1.0, 1.0);
        if (soilType.contains("沙") || soilType.contains("砂")) return new SoilMultipliers(soilType + " · 保水偏弱", 1.22, 0.85);
        if (soilType.contains("黏") || soilType.contains("粘")) return new SoilMultipliers(soilType + " · 易渍涝", 0.90, 1.25);
        return new SoilMultipliers(soilType, 1.0, 1.0);
    }

    private static int phaseIndex(String stage) {
        if (stage == null) return 0;
        return switch (stage) {
            case "花针期" -> 1;
            case "结荚期" -> 2;
            case "饱果期", "收获期", Agronomy.HARVESTED -> 3;
            default -> 0;
        };
    }

    private static double stageWaterKy(int phase) {
        return switch (phase) {
            case 0 -> 0.28;
            case 1 -> 0.80;
            case 2 -> 0.78;
            default -> 0.55;
        };
    }

    private static double computeProgress(Long daysAfterSow, int cycle, String stage) {
        if (Agronomy.HARVESTED.equals(stage)) return 1.0;
        if (daysAfterSow == null || daysAfterSow < 0) return 0.05;
        return clamp((double) daysAfterSow / Math.max(60, cycle), 0.05, 1.0);
    }

    private static double computeVpdKpa(Double airTempC, Double humidityPct) {
        if (airTempC == null || humidityPct == null) return 0.0;
        double svp = 0.6108 * Math.exp((17.27 * airTempC) / (airTempC + 237.3));
        return Math.max(0.0, svp * (1.0 - clamp(humidityPct, 5.0, 100.0) / 100.0));
    }

    private static double forecastRainMm(List<FieldWeather.Day> days, int maxDays) {
        if (days == null || days.isEmpty()) return 0.0;
        return days.stream().limit(maxDays)
                .mapToDouble(d -> d.precipitationMm() == null ? 0.0 : Math.max(0.0, d.precipitationMm()))
                .sum();
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static BigDecimal rd(double value) {
        return BigDecimal.valueOf(Double.isFinite(value) ? value : 0.0).setScale(2, RoundingMode.HALF_UP);
    }
}
