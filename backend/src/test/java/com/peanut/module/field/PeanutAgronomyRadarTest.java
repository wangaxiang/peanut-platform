package com.peanut.module.field;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class PeanutAgronomyRadarTest {
    private final DemoScenarioService scenarios=new DemoScenarioService(Clock.systemUTC());
    private static final LocalDate TODAY=LocalDate.of(2026,9,16);
    private static final PeanutAgronomyRadar.Scenario LIVE=new PeanutAgronomyRadar.Scenario(false,"live","真实实况",null);
    private static final FieldWeather.SprayWindow CLEAR=new FieldWeather.SprayWindow("potential",8d,10d,0d,List.of());
    private static final FieldWeather.SprayWindow RAIN=new FieldWeather.SprayWindow("avoid",15d,85d,12d,List.of());

    @Test
    void dryHeatAndRainBeforeHarvestTakePriority() {
        var scenario=DemoScenarioService.Scenario.HARVEST;
        var result=PeanutAgronomyRadar.evaluate(new PeanutAgronomyRadar.Input(6,"地块",scenario.stage,(long)scenario.days,
                125,scenarios.date(scenario),LIVE,scenario.fc,scenario.soil,scenario.air,scenario.humidity,.61,64d,CLEAR,scenarios.days(scenario)));
        assertThat(result.aflatoxin().level()).isEqualTo("high");
        assertThat(result.aflatoxin().factors()).extracting(PeanutAgronomyRadar.Factor::value).contains("30.8 °C","39.0 % FC");
        assertThat(result.harvestWindow().status()).isEqualTo("urgent_before_rain");
        assertThat(result.harvestWindow().clearDryDaysAhead()).isEqualTo(3);
        assertThat(result.harvestWindow().daysRemaining()).isEqualTo(9);
        assertThat(result.priorityAction().level()).isEqualTo("high");
    }

    @Test
    void wetPodsAndConsecutiveRainEachRaiseRisk() {
        var wet=report("饱果期",112L,72d,24d,.6,CLEAR,List.of());
        assertThat(wet.aflatoxin().level()).isEqualTo("high");
        var rain=report("饱果期",112L,60d,24d,.6,RAIN,List.of(day(1,5),day(2,5)));
        assertThat(rain.aflatoxin().level()).isEqualTo("high");
        assertThat(rain.aflatoxin().factors()).extracting(PeanutAgronomyRadar.Factor::label).contains("连续降雨");
    }

    @Test
    void quietSeedlingAndDryFloweringSortNaturally() {
        var seedling=report("苗期",22L,45d,22d,.5,CLEAR,List.of());
        assertThat(seedling.aflatoxin().level()).isEqualTo("inactive");
        assertThat(seedling.growthControl().status()).isEqualTo("not_due");
        assertThat(seedling.harvestWindow().status()).isEqualTo("early");
        assertThat(seedling.priorityAction().level()).isEqualTo("ok");
        assertThat(report("花针期",48L,43d,26.8,.58,CLEAR,List.of()).priorityAction().ctaRoute())
                .isEqualTo("#/operations?tab=irrigation&fieldId=6");
    }

    @Test
    void growthControlRequiresWetEnoughSoilAndSprayConditions() {
        var open=report("结荚期",64L,64d,24d,.84,CLEAR,List.of());
        assertThat(open.growthControl().status()).isEqualTo("window_open");
        assertThat(open.growthControl().canSprayNow()).isTrue();
        var dry=report("结荚期",64L,54.9,24d,.84,CLEAR,List.of());
        assertThat(dry.growthControl().status()).isEqualTo("drought_hold");
        assertThat(dry.growthControl().canSprayNow()).isFalse();
        var rainy=report("结荚期",64L,78.5,24d,.84,RAIN,List.of());
        assertThat(rainy.growthControl().status()).isEqualTo("rain_wait");
        assertThat(rainy.priorityAction().title()).contains("先排涝");
    }

    @Test
    void findsDryHarvestWindowOnlyWithContiguousForecast() {
        var optimal=report("饱果期",120L,55d,25d,.6,CLEAR,List.of(day(1,0),day(2,0),day(3,0)));
        assertThat(optimal.harvestWindow().status()).isEqualTo("optimal");
        assertThat(optimal.harvestWindow().estimatedStartDate()).isEqualTo(TODAY.plusDays(1));
        var gap=report("饱果期",120L,55d,25d,.6,CLEAR,List.of(day(1,0),day(3,0)));
        assertThat(gap.harvestWindow().status()).isEqualTo("approaching");
    }

    private static PeanutAgronomyRadar.RadarReport report(String stage,Long days,double fc,double soil,double ndvi,
                                                         FieldWeather.SprayWindow spray,List<FieldWeather.Day> forecast) {
        return PeanutAgronomyRadar.evaluate(new PeanutAgronomyRadar.Input(6,"地块",stage,days,125,TODAY,LIVE,fc,soil,25d,60d,ndvi,
                70d,spray,forecast));
    }
    private static FieldWeather.Day day(int offset,double rain) {
        return new FieldWeather.Day(TODAY.plusDays(offset),rain==0?"晴":"雨",28d,20d,rain==0?10d:85d,rain,8d);
    }
}
