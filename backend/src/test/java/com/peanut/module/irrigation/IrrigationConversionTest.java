package com.peanut.module.irrigation;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class IrrigationConversionTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void limitsSuggestedDurationAndRoundsForDisplay() {
        var result=IrrigationContext.convert(prescription("40","50","5","5","5"), 1L, 1, new BigDecimal("60"));
        assertThat(result.durationMin()).isEqualTo(180);
        assertThat(result.waterAmountM3()).isEqualByComparingTo("10.80");
        assertThat(result.fertilizer().nKg().scale()).isEqualTo(2);
        assertThat(result.fertilizer().concentrationPct().scale()).isEqualTo(3);
        assertThat(result.advisory()).contains("过磷酸钙","避免堵塞滴头");
        assertThat(IrrigationCompletion.kg(new BigDecimal("73.434363"))).isEqualTo("73.43");
        assertThat(IrrigationCompletion.kg(new BigDecimal("68.800100"))).isEqualTo("68.8");
    }

    @Test
    void increasesSplitCountIfRoundingWouldExceedSafeConcentration() {
        var result=IrrigationContext.convert(prescription("0.0025","0.0351","0.0351","0.0351","0.0127"),
                1L,1,new BigDecimal("60"));
        assertThat(result.applicationCount()).isEqualTo(2);
        assertThat(IrrigationContext.concentration(result.fertilizer(),result.waterAmountM3()))
                .isLessThanOrEqualTo(new BigDecimal("0.4"));
    }

    private IrrigationContext.Prescription prescription(String area,String n,String p,String k,String ca) {
        var summary=json.createObjectNode().put("total_area_mu",new BigDecimal(area)).put("total_n_kg",new BigDecimal(n))
                .put("total_p2o5_kg",new BigDecimal(p)).put("total_k2o_kg",new BigDecimal(k)).put("total_cao_kg",new BigDecimal(ca));
        return new IrrigationContext.Prescription(1,1,"测试处方","fertilize","draft",summary);
    }
}
