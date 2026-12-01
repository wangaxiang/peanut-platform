package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AgronomyTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 1);

    @ParameterizedTest
    @CsvSource({"21,30,70", "15,30,50", "0,10,0", "60,60,100", "100,10,1000"})
    void convertsVwcToRelativeFieldCapacity(double vwc, double capacity, double expected) {
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, vwc, capacity).orElseThrow())
                .isCloseTo(expected, within(1e-9));
    }

    @Test
    void omitsUnknownInvalidAndLegacyValues() {
        assertThat(Agronomy.relativeFc("soil_moisture_legacy_pct", 21.0, 30.0)).isEmpty();
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, 21.0, null)).isEmpty();
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, null, 30.0)).isEmpty();
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, -1.0, 30.0)).isEmpty();
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, Double.NaN, 30.0)).isEmpty();
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, 101.0, 30.0)).isEmpty();
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, 21.0, 9.99)).isEmpty();
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, 21.0, 60.01)).isEmpty();
        assertThat(Agronomy.relativeFc(Agronomy.VWC_METRIC, 21.0, Double.POSITIVE_INFINITY)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"0,苗期", "260,花针期", "620,结荚期", "1050,饱果期", "1520,收获期"})
    void recognizesGddBoundariesEvenWhenCycleDiffers(double gdd, String expected) {
        assertThat(Agronomy.stage(TODAY.minusDays(110), TODAY, 125, gdd, null, null)).isEqualTo(expected);
    }

    @Test
    void prefersRecentManualStageAndScalesCycleWhenWeatherIsMissing() {
        var sow = TODAY.minusDays(48);
        assertThat(Agronomy.stage(sow,TODAY,105,1200.0,"苗期",TODAY.minusDays(14))).isEqualTo("苗期");
        assertThat(Agronomy.stage(sow,TODAY,105,1200.0,"苗期",TODAY.minusDays(15))).isEqualTo("饱果期");
        assertThat(Agronomy.stage(sow,TODAY,105,null,"苗期",TODAY.plusDays(1))).isEqualTo("结荚期");
        assertThat(Agronomy.stage(sow,TODAY,135,null,null,null)).isEqualTo("花针期");
        assertThat(Agronomy.stage(TODAY.plusDays(1),TODAY,125,null,null,null)).isEqualTo("未播种");
    }
}
