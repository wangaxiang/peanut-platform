package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class FieldWeatherTest {
    @Test
    void usesOnlyForecastHoursWithinTheNext48Hours() {
        var now=LocalDateTime.of(2026,12,10,20,0);
        assertThat(FieldWeather.maxPrecipitationProbability48h(List.of(
                new FieldWeather.Hour(now.minusHours(1),71,-2d,100d,null,null),
                new FieldWeather.Hour(now.plusHours(1),71,-1.4d,null,null,null),
                new FieldWeather.Hour(now.plusHours(24),71,-1.4d,70d,null,null),
                new FieldWeather.Hour(now.plusHours(48),71,0d,75d,null,null),
                new FieldWeather.Hour(now.plusHours(49),71,-2d,99d,null,null)),now)).isEqualTo(75d);
        assertThat(FieldWeather.maxPrecipitationProbability48h(List.of(),now)).isNull();
    }
    @Test
    void usesRemainingHoursAndDistinguishesSprayAndFlightWindLimits() {
        var start=LocalDateTime.of(2026,5,1,8,0);
        var today=FieldWeather.remainingToday(List.of(
                new FieldWeather.Hour(start,61,9d,90d,18d,31d),
                new FieldWeather.Hour(start.plusHours(8),0,23d,5d,0d,14d),
                new FieldWeather.Hour(start.plusDays(1),61,19d,90d,20d,31d)),start.plusHours(6));
        assertThat(today.precipitationMm()).isZero();
        assertThat(today.lowC()).isEqualTo(23);
        assertThat(FieldWeather.flightConditions(today,14d,0d).risky()).isFalse();
        assertThat(FieldWeather.assessSpray(today,14d,0d).status()).isEqualTo("avoid");
    }

    @Test
    void reportsColdAndHeavyRainAndUsesStageSpecificDroughtThreshold() {
        var day=new FieldWeather.Day(java.time.LocalDate.of(2026,5,1),"雨",35d,11d,90d,50d,5d);
        assertThat(FieldWeather.tips(List.of(day),"苗期",48d))
                .anyMatch(tip->tip.contains("烂种")).anyMatch(tip->tip.contains("涝害"))
                .noneMatch(tip->tip.contains("墒情偏低"));
        assertThat(FieldWeather.tips(List.of(day),"花针期",48d)).anyMatch(tip->tip.contains("墒情偏低"));
    }
}
