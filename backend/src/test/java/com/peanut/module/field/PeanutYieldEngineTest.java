package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class PeanutYieldEngineTest {

    @Test
    void floweringDroughtTriggersCompoundCouplingAndPositiveActionRoi() {
        var hotDryForecast = List.of(
                new FieldWeather.Day(LocalDate.of(2026, 7, 16), "晴", 33.0, 23.0, 10.0, 0.0, 8.0),
                new FieldWeather.Day(LocalDate.of(2026, 7, 17), "晴", 34.0, 24.0, 10.0, 0.0, 9.0),
                new FieldWeather.Day(LocalDate.of(2026, 7, 18), "晴", 33.0, 23.0, 15.0, 0.0, 8.0));
        var input = baseInput("花针期", 48L, "沙壤土", 43.0, 26.8, 32.0, 44.0, hotDryForecast, 0.58, 68.0, 8.0, 0, false, false, 0, "inactive");
        var report = PeanutYieldEngine.evaluate(input);

        assertThat(report.estimatedYieldKgPerMu().doubleValue()).isLessThan(310.0);
        assertThat(report.compoundCouplings()).anyMatch(s -> s.contains("干热风"));
        assertThat(report.sevenDayOutlook().avoidableLossYuanPerMu().doubleValue()).isGreaterThan(80.0);
        assertThat(report.sevenDayOutlook().marginalRoi().doubleValue()).isGreaterThan(2.0);

        // What-If 模拟立即补灌补钙，估产显著回升
        var improved = PeanutYieldEngine.simulateAction(input, PeanutYieldEngine.WhatIfAction.IRRIGATION_AND_CALCIUM);
        assertThat(improved.estimatedYieldKgPerMu().doubleValue()).isGreaterThan(report.estimatedYieldKgPerMu().doubleValue() + 30.0);
    }

    @Test
    void kalmanAssimilationDetectsHiddenStressWithoutDoubleCounting() {
        // 环境正常但无人机 NDVI 突然跌至 0.44 且红区 25% -> 应触发隐性胁迫诊断
        var hidden = baseInput("花针期", 46L, "壤土", 66.0, 24.5, 27.0, 62.0, List.of(), 0.44, 52.0, 25.0, 0, true, false, 0, "inactive");
        var hiddenReport = PeanutYieldEngine.evaluate(hidden);
        assertThat(hiddenReport.assimilation().applied()).isTrue();
        assertThat(hiddenReport.assimilation().hiddenStressDetected()).isTrue();
        assertThat(hiddenReport.estimatedYieldKgPerMu().doubleValue()).isLessThan(340.0);

        // 当环境已经解释了低冠层时，同化残差应较小（不发生灾难性重复扣分）
        var explained = baseInput("花针期", 46L, "壤土", 43.0, 26.8, 31.2, 46.0, List.of(), 0.58, 68.0, 8.0, 1, false, false, 0, "inactive");
        var explainedReport = PeanutYieldEngine.evaluate(explained);
        assertThat(Math.abs(explainedReport.assimilation().residual().doubleValue())).isLessThan(0.18);
        assertThat(explainedReport.estimatedYieldKgPerMu().doubleValue()).isGreaterThan(220.0);
    }

    @Test
    void harvestAflatoxinAndPreHarvestRainApplyQualityPriceDiscount() {
        var rainForecast = List.of(
                new FieldWeather.Day(LocalDate.of(2026, 9, 17), "晴", 33.0, 23.0, 10.0, 0.0, 8.0),
                new FieldWeather.Day(LocalDate.of(2026, 9, 20), "大雨", 28.0, 21.0, 85.0, 24.0, 15.0),
                new FieldWeather.Day(LocalDate.of(2026, 9, 21), "中雨", 27.0, 21.0, 80.0, 18.0, 14.0));
        var input = baseInput("饱果期", 116L, "壤土", 39.0, 30.8, 33.5, 42.0, rainForecast, 0.61, 64.0, 8.0, 0, true, true, 85, "high");
        var report = PeanutYieldEngine.evaluate(input);

        assertThat(report.qualityPricing().aflatoxinFactor().doubleValue()).isLessThan(0.90);
        assertThat(report.qualityPricing().effectivePriceYuanPerKg().doubleValue()).isLessThan(8.0);
        assertThat(report.compoundCouplings()).anyMatch(s -> s.contains("先旱后涝"));
        assertThat(report.uncertaintyPct().doubleValue()).isLessThan(5.0);
    }

    @Test
    void sandySoilSuffersMoreFromDroughtThanLoamAndConfidenceShrinksAcrossStages() {
        var sandy = PeanutYieldEngine.evaluate(baseInput("花针期", 48L, "沙土", 44.0, 26.0, 29.0, 55.0, List.of(), null, null, null, 0, false, false, 0, "inactive"));
        var loam = PeanutYieldEngine.evaluate(baseInput("花针期", 48L, "壤土", 44.0, 26.0, 29.0, 55.0, List.of(), null, null, null, 0, false, false, 0, "inactive"));
        assertThat(sandy.estimatedYieldKgPerMu().doubleValue()).isLessThan(loam.estimatedYieldKgPerMu().doubleValue());

        var seedling = PeanutYieldEngine.evaluate(baseInput("苗期", 14L, "壤土", 52.0, 18.0, 20.0, 60.0, List.of(), null, null, null, 0, false, false, 0, "inactive"));
        var latePod = PeanutYieldEngine.evaluate(baseInput("饱果期", 112L, "壤土", 55.0, 24.0, 26.0, 60.0, List.of(), 0.65, 78.0, 5.0, 0, true, true, 10, "low"));
        assertThat(latePod.uncertaintyPct().doubleValue()).isLessThan(seedling.uncertaintyPct().doubleValue());
    }

    private static PeanutYieldEngine.Input baseInput(
            String stage, Long days, String soilType, Double fc, Double soilC, Double airC, Double humidity,
            List<FieldWeather.Day> forecast, Double ndvi, Double green, Double red,
            int pendingHigh, boolean calcium, boolean growthControl, int aflaScore, String aflaLevel) {
        return new PeanutYieldEngine.Input(
                6L, "东区3号田", 252.55, soilType, "花育25号", 125, stage, days,
                350.0, 8.60, 1.0, 0, null, null,
                fc, fc != null, false, soilC, soilC != null, airC, humidity, forecast,
                ndvi, green, null, red, ndvi == null ? null : 2, false, List.of(),
                pendingHigh, 0, 0, 1, pendingHigh > 0, false, calcium, growthControl,
                1, 0, 1, aflaScore, aflaLevel, "not_due", false, "live", "真实实况");
    }
}
