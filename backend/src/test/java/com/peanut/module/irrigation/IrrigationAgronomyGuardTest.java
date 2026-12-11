package com.peanut.module.irrigation;

import static org.assertj.core.api.Assertions.assertThat;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class IrrigationAgronomyGuardTest {
    @Test
    void appliesTemperatureRainAndPhenologyThresholds() {
        var water = new IrrigationAgronomyGuard.Task("water_only",181,null,null);
        var fullPod = new IrrigationAgronomyGuard.Profile("饱果期",66.0,false);
        var frozen = IrrigationAgronomyGuard.evaluate(fullPod,new IrrigationAgronomyGuard.Weather(0.0,0.0,60.0),water);
        assertThat(frozen).extracting(IrrigationAgronomyGuard.Guardrail::code)
                .containsExactly("freeze","wet_full_pod","rain_skip","long_duration");
        assertThat(frozen.getFirst().level()).isEqualTo("block");
        assertThat(IrrigationAgronomyGuard.evaluate(new IrrigationAgronomyGuard.Profile("花针期",76.0,false),
                new IrrigationAgronomyGuard.Weather(10.0,0.1,20.0),water))
                .extracting(IrrigationAgronomyGuard.Guardrail::code).contains("wet_soil","low_temp","rain_skip");
        for (String stage : new String[]{"收获期","已收获/休耕"}) {
            assertThat(IrrigationAgronomyGuard.evaluate(new IrrigationAgronomyGuard.Profile(stage,null,true),
                    new IrrigationAgronomyGuard.Weather(24.0,0.0,20.0),water))
                    .anyMatch(guard->guard.level().equals("block") && guard.code().equals("harvest"));
        }
        assertThat(IrrigationAgronomyGuard.evaluate(new IrrigationAgronomyGuard.Profile("饱果期",65.0,false),
                new IrrigationAgronomyGuard.Weather(24.0,0.0,59.0),
                new IrrigationAgronomyGuard.Task("water_only",180,null,null)))
                .singleElement().satisfies(guard -> assertThat(guard.message()).contains("50–60% FC"));
        assertThat(IrrigationAgronomyGuard.evaluate(new IrrigationAgronomyGuard.Profile("苗期",95.0,true),
                new IrrigationAgronomyGuard.Weather(24.0,0.0,20.0),water))
                .extracting(IrrigationAgronomyGuard.Guardrail::code).contains("moisture_unverified").doesNotContain("wet_soil");
    }

    @Test
    void checksConcentrationIncludingThresholdsAndRatesDeclaredBelowTheMixRatio() {
        check("0.50",null,"moisture_range","ok");
        check("0.51",null,"fertilizer_concentration","warn");
        check("0.80",null,"fertilizer_concentration","warn");
        check("0.81",null,"fertilizer_burn","block");
        check("0.20",new BigDecimal("9"),"fertilizer_burn","block");
    }

    private void check(String concentration, BigDecimal kg, String code, String level) {
        var fertilizer = new IrrigationProtocol.Fertilizer(kg,null,null,null,new BigDecimal(concentration));
        assertThat(IrrigationAgronomyGuard.evaluate(new IrrigationAgronomyGuard.Profile("结荚期",70d,false),
                new IrrigationAgronomyGuard.Weather(22d,0d,59d),
                new IrrigationAgronomyGuard.Task("fertigation",30,BigDecimal.ONE,fertilizer)))
                .containsExactly(new IrrigationAgronomyGuard.Guardrail(level,code,
                        switch (code) {
                            case "moisture_range" -> "当前生育期适宜墒情 60–75% FC。";
                            case "fertilizer_burn" -> "肥液浓度超过 0.8%，有严重烧根风险。";
                            default -> "肥液浓度超过 0.5%，请核对配比并适度稀释。";
                        }));
    }
}
