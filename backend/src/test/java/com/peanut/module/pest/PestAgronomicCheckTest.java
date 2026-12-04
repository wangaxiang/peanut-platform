package com.peanut.module.pest;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PestAgronomicCheckTest {
    @Test
    void checksUnusualStageAndWeatherBeforeConfidence() {
        assertThat(PestAgronomicCheck.assess("苗期", Set.of("白绢病"), .92, "agreed", 25d, 88d, 75d, true, false).status())
                .isEqualTo("caution");
        assertThat(PestAgronomicCheck.assess("收获期", Set.of("叶斑病"), .92, "unreviewed", 25d, 88d, 75d, true, false).summary())
                .contains("荚果腐烂");
        assertThat(PestAgronomicCheck.assess("饱果期", Set.of("红蜘蛛"), .93, "unreviewed", 25d, 86d, 75d, true, true).summary())
                .contains("丝网");
    }

    @Test
    void distinguishesConfidenceFromReviewedIdentificationsAndMissingEvidence() {
        assertThat(PestAgronomicCheck.assess("结荚期", Set.of("叶斑病"), .59, "unreviewed", 25d, 84d, 70d, false, false).summary())
                .contains("60%");
        assertThat(PestAgronomicCheck.assess("结荚期", Set.of("叶斑病"), .59, "revised", 25d, 84d, 70d, false, false).status())
                .isEqualTo("consistent");
        assertThat(PestAgronomicCheck.assess("未播种", Set.of(), null, "unreviewed", null, null, null, false, false))
                .matches(result -> result.stage().equals("未设置播期") && result.status().equals("neutral"));
        assertThat(PestAgronomicCheck.assess("结荚期", Set.of("锈病"), .99, "rejected", 25d, 84d, 75d, true, true).status())
                .isEqualTo("neutral");
    }
}
