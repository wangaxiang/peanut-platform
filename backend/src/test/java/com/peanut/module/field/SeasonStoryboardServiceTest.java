package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SeasonStoryboardServiceTest {
    private static final LocalDate SOW = LocalDate.of(2026,5,1);
    private static final SeasonStoryboardService.Scenario LIVE = new SeasonStoryboardService.Scenario(false,"live","真实实况",null);

    @Test
    void alignsAllSixPhasesWithAgronomyAndKeepsSowingInTheFirstPhase() {
        var report=SeasonStoryboardService.assemble(field("结荚期",64L),LIVE,List.of(
                milestone(125,"farm"),milestone(85,"pest"),milestone(55,"flight"),
                milestone(25,"prescription"),milestone(14,"irrigation"),milestone(0,"farm")));
        assertThat(report.stages()).extracting(SeasonStoryboardService.Stage::name)
                .containsExactly("出苗期","苗期","花针期","结荚期","饱果期","收获期");
        assertThat(report.stages()).extracting(s->s.events().getFirst().category())
                .containsExactly("farm","irrigation","prescription","flight","pest","farm");
        assertThat(report.stages()).extracting(SeasonStoryboardService.Stage::status)
                .containsExactly("completed","completed","completed","current","upcoming","upcoming");
        assertThat(report.stages().get(2).dayRange()).isEqualTo("播后 25–54 天");
        assertThat(report.summary().totalPestHandled()).isEqualTo(1);
        assertThat(report.summary().totalWaterM3()).isEqualByComparingTo("57.60");
    }

    @Test
    void updatesCurrentPhaseFromScenarioWithoutMovingHistoricalMilestones() {
        var scene=new SeasonStoryboardService.Scenario(true,"flowering_drought","花针期干旱缺钙",LocalDate.of(2026,7,15));
        var report=SeasonStoryboardService.assemble(field("花针期",48L),scene,List.of(milestone(14,"irrigation")));
        assertThat(report.stages().get(1).events()).hasSize(1);
        assertThat(report.stages().get(2).status()).isEqualTo("current");
        assertThat(report.summary().progressPct()).isEqualTo(38);
        assertThat(report.summary().scenario()).isEqualTo(scene);
    }

    @Test
    void leavesAnUnsownFieldWithoutInventingMaturityProgress() {
        var report=SeasonStoryboardService.assemble(field("未播种",null),LIVE,List.of());
        assertThat(report.summary().progressPct()).isNull();
        assertThat(report.stages()).allMatch(stage->stage.status().equals("upcoming"));
    }

    private static FieldVO field(String stage, Long days) {
        return new FieldVO(1L,"东区",new ObjectMapper().createObjectNode(),new BigDecimal("12"),"壤土",
                "花育25号",SOW,null,null,null,null,stage,days,null,125,null,null,"days",null);
    }

    private static SeasonStoryboardService.Milestone milestone(int day,String category) {
        return new SeasonStoryboardService.Milestone(new SeasonStoryboardService.Event(SOW.plusDays(day),category,"记录",
                "已归档",false,"#/fields",category.equals("irrigation")?new BigDecimal("57.60"):null,Map.of()),
                category.equals("pest"));
    }
}
