package com.peanut.module.pest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class PestScanServiceTest {
    @Test
    void acceptsOnlyPairedFiniteWgs84Coordinates() {
        assertThat(PestScanService.manualPoint(null, null)).isNull();
        assertThat(PestScanService.manualPoint(0d, 0d).source()).isEqualTo("manual_pick");
        assertThatThrownBy(() -> PestScanService.manualPoint(36d, null)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> PestScanService.manualPoint(91d, 117d)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> PestScanService.manualPoint(Double.NaN, 117d)).isInstanceOf(ResponseStatusException.class);
    }
}
