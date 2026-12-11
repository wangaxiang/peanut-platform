package com.peanut.module.field;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

class FieldEconomicsServiceTest {
    @Test
    void computesZeroWorkBaseCostAndHandlesAnEmptyPermissionScope() {
        var defaults=FieldEconomicsService.summarize(180,null,List.of()).defaultProfile();
        var report=FieldEconomicsService.summarize(180,defaults,List.of(
                new FieldEconomicsService.Usage(1,"南田",d("10"),defaults,d("0"),d("0"),d("0"),d("0"),d("0"),false)));
        assertThat(report.totals().totalInputYuan()).isEqualByComparingTo("3600.00");
        assertThat(report.perMu().expectedNetProfitPerMu()).isEqualByComparingTo("2650.00");
        assertThat(report.breakdown().getFirst().sharePct()).isEqualByComparingTo("100.00");
        var jdbc=mock(JdbcClient.class);
        var service=new FieldEconomicsService(jdbc,Clock.systemUTC());
        assertThat(service.read(null,List.of(),30).perMu().expectedNetProfitPerMu()).isEqualByComparingTo("0");
        assertThatThrownBy(()->service.read(2L,List.of(1L),30)).isInstanceOfSatisfying(ResponseStatusException.class,
                e->assertThat(e.getStatusCode().value()).isEqualTo(403));
        assertThatThrownBy(()->service.read(null,null,366)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->service.save(1L,new FieldEconomicsService.Profile(d("1.123"),d("7.5"),d("32"),d("0"),
                d("350"),d("8.6")))).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(jdbc);
    }

    @Test
    void calculatesAreaWeightedRevenueCostAndSavings() {
        var defaults=FieldEconomicsService.summarize(180,null,List.of()).defaultProfile();
        var custom=new FieldEconomicsService.Profile(d("2"),d("10"),d("20"),d("0"),d("100"),d("5"));
        var report=FieldEconomicsService.summarize(180,null,List.of(
                new FieldEconomicsService.Usage(1,"南田",d("10"),defaults,d("57.60"),d("10"),d("3"),d("60"),d("20"),true),
                new FieldEconomicsService.Usage(2,"北田",d("20"),custom,d("0"),d("0"),d("0"),d("0"),d("0"),false)));
        assertThat(report.totals().waterCostYuan()).isEqualByComparingTo("69.12");
        assertThat(report.totals().precisionSavingYuan()).isEqualByComparingTo("84.00");
        assertThat(report.perMu().expectedRevenuePerMu()).isEqualByComparingTo("1336.67");
        assertThat(report.perMu().expectedNetProfitPerMu()).isEqualByComparingTo("1208.66");
        assertThat(report.perMu().traditionalNetProfitPerMu()).isEqualByComparingTo("1205.86");
        assertThat(report.hasSimulatedData()).isTrue();
    }

    @Test
    void reconcilesPerMuBreakdownAndSharesWithoutPennyDriftOnFractionalAcreage() {
        var defaults=FieldEconomicsService.summarize(180,null,List.of()).defaultProfile();
        var report=FieldEconomicsService.summarize(180,defaults,List.of(
                new FieldEconomicsService.Usage(6,"东区3号田",d("252.55"),defaults,d("57.60"),d("220.29"),d("252.55"),d("0"),d("0"),true)));
        var sumPerMu=report.breakdown().stream().map(FieldEconomicsService.Cost::perMuYuan).reduce(BigDecimal.ZERO,BigDecimal::add);
        var sumShare=report.breakdown().stream().map(FieldEconomicsService.Cost::sharePct).reduce(BigDecimal.ZERO,BigDecimal::add);
        assertThat(sumPerMu).isEqualByComparingTo(report.perMu().totalInputPerMu());
        assertThat(sumShare).isEqualByComparingTo("100.00");
    }

    private static BigDecimal d(String s) { return new BigDecimal(s); }
}
