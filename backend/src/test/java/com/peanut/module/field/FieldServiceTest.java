package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FieldServiceTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-07-01T00:00:00Z"), ZoneOffset.UTC);
    private final FieldService fields = new FieldService(mock(FieldRepository.class), CLOCK, new ObjectMapper());

    @ParameterizedTest
    @CsvSource({
        "-1, 未播种", "0, 播种期", "6, 播种期", "7, 出苗期", "13, 出苗期", "14, 苗期", "24, 苗期", "25, 花针期", "54, 花针期",
        "30, 花针期", "55, 结荚期", "60, 结荚期", "84, 结荚期", "85, 饱果期", "90, 饱果期", "119, 饱果期", "120, 收获期", "125, 收获期"
    })
    void usesSpecifiedGrowthStageBoundaries(long days, String stage) {
        LocalDate sowDate = LocalDate.now(CLOCK).minusDays(days);
        assertThat(fields.calcDaysAfterSow(sowDate)).isEqualTo(days);
        assertThat(fields.calcGrowthStage(sowDate)).isEqualTo(stage);
    }

    @Test
    void rejectsRawAreaBelowMinimumBeforeRounding() {
        var repo=mock(FieldRepository.class);
        var service=new FieldService(repo,CLOCK,new ObjectMapper());
        String geometry="""
                {"type":"Polygon","coordinates":[[[115,36],[115.0001,36],[115.0001,36.0001],[115,36]]]}
                """;
        when(repo.calculateAreaMu(geometry)).thenReturn(new BigDecimal("0.009"));
        assertThatThrownBy(() -> service.create(new FieldCreateRequest("小地块",geometry,null,null,null,null,null)))
                .hasMessageContaining("至少为 0.01 亩");
        org.mockito.Mockito.verify(repo).calculateAreaMu(geometry);
        verifyNoMoreInteractions(repo);
    }

    @Test
    void treatsMissingSowingDateAsUnsown() {
        assertThat(fields.calcDaysAfterSow(null)).isNull();
        assertThat(fields.calcGrowthStage(null)).isEqualTo("未播种");
    }

    @Test
    void recomputesGrowthStageWhenTheDateChanges() {
        LocalDate sowDate = LocalDate.now(CLOCK).minusDays(24);
        FieldService tomorrow = new FieldService(mock(FieldRepository.class), Clock.offset(CLOCK, Duration.ofDays(1)), new ObjectMapper());

        assertThat(fields.calcGrowthStage(sowDate)).isEqualTo("苗期");
        assertThat(tomorrow.calcGrowthStage(sowDate)).isEqualTo("花针期");
    }
}
