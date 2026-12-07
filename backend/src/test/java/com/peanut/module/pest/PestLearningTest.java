package com.peanut.module.pest;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PestLearningTest {
    @Test
    void checksSixtyFourBitHammingDistanceAndRejectsMissingHashes() {
        Long all = PestPriorityService.hash("ffffffffffffffff");
        assertThat(PestPriorityService.similar(all, PestPriorityService.hash("ffffffffffffffc0"))).isTrue();
        assertThat(PestPriorityService.similar(all, PestPriorityService.hash("ffffffffffffff80"))).isFalse();
        assertThat(PestPriorityService.similar(all, PestPriorityService.hash("bad"))).isFalse();
    }

    @Test
    void computesCoverageUnionAndRejectsReversedBoxes() throws Exception {
        var json = new ObjectMapper();
        var boxes = json.readTree("""
                [{"name":"叶斑病","type":"disease","source":"ai_adjusted","bbox":[0,0,50,50]},
                 {"name":"叶斑病","type":"disease","source":"expert_added","bbox":[25,25,75,75]}]
                """);
        assertThat(PestBoxes.ratio(PestBoxes.validate(boxes,100,100,json),100,100)).isEqualTo(.4375);
        ((com.fasterxml.jackson.databind.node.ArrayNode) boxes.get(1).get("bbox")).set(2, json.getNodeFactory().numberNode(1));
        assertThatThrownBy(() -> PestBoxes.validate(boxes,100,100,json))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test
    void degradesGracefullyWhenDirectionIsMissing() {
        var weather = org.mockito.Mockito.mock(com.peanut.module.field.FieldWeather.class);
        org.mockito.Mockito.when(weather.wind(1)).thenReturn(new com.peanut.module.field.FieldWeather.Wind(null, 5.0));
        var analytics = new PestMonitoringAnalytics(null, new ObjectMapper(), java.time.Clock.systemUTC(), weather, null);
        var result = analytics.spread(java.util.List.of(java.util.Map.of("field_id",1,"pest_name","锈病","lat",36,"lng",118)));
        assertThat(result).containsEntry("degraded",true).containsEntry("missingWindCount",1)
                .containsEntry("sectors", java.util.List.of());
    }

    @Test
    void comparesRatesAcrossUnequalWindowsAndHandlesZeroBaseline() {
        assertThat(PestMonitoringAnalytics.warning(3,2).active()).isTrue();
        assertThat(PestMonitoringAnalytics.warning(3,3).active()).isFalse();
        assertThat(PestMonitoringAnalytics.warning(2,0).active()).isFalse();
        assertThat(PestMonitoringAnalytics.warning(3,0).active()).isTrue();
        assertThat(PestMonitoringAnalytics.warning(3,0).increasePct()).isNull();
    }
}
