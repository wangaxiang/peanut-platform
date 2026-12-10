package com.peanut.module.iot;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.HashMap;
import org.junit.jupiter.api.Test;

class AgronomyTelemetryTest {
    @Test
    void interpolatesMissingTemperatureWhenAtLeastEightyFivePercentIsPresent() {
        var start = LocalDate.of(2026,5,1);
        var daily = new HashMap<LocalDate,Double>();
        for (int day=0;day<7;day++) daily.put(start.plusDays(day),20d+day);
        daily.remove(start.plusDays(3));
        assertThat(AgronomyTelemetry.accumulatedGdd(daily,start,start.plusDays(7))).isEqualTo(77);
        daily.remove(start.plusDays(4));
        assertThat(AgronomyTelemetry.accumulatedGdd(daily,start,start.plusDays(7))).isNull();
    }
}
