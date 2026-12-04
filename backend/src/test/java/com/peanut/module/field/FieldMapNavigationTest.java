package com.peanut.module.field;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FieldMapNavigationTest {
    @Test
    void convertsChineseAdministrativeLabelsWithoutDuplicates() throws Exception {
        var json = new ObjectMapper().readTree("""
                {"features":[{"geometry":{"coordinates":[115.61,36.14]},
                  "properties":{"state":"河南省","county":"濮阳市","city":"濮阳市","district":"清丰县","name":"城关镇"}},
                  {"geometry":{"coordinates":[null,36.14]},"properties":{"name":"无效位置"}}]}
                """);
        assertThat(FieldGeocoding.readPlaces(json))
                .containsExactly(new FieldGeocoding.Place("河南省 · 濮阳市 · 清丰县 · 城关镇",115.61,36.14));
    }

    @Test
    void distinguishesWeatherAdvisoriesFromMissingOrCalmWeather() {
        var windy = new FieldWeather.Day(LocalDate.of(2026,12,4),"阴",16d,10d,10d,0d,20d);
        assertThat(FieldWeather.flightConditions(windy,9d,0d).risky()).isTrue();
        assertThat(FieldWeather.flightConditions(null,8d,1d).reasons()).containsExactly("当前有降水");
        assertThat(FieldWeather.flightConditions(null,null,null).available()).isFalse();
        var calm = FieldWeather.flightConditions(null,8d,0d);
        assertThat(calm.available()).isTrue();
        assertThat(calm.risky()).isFalse();
    }
}
