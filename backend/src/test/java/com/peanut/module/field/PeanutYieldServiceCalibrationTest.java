package com.peanut.module.field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

class PeanutYieldServiceCalibrationTest {
    private final Clock clock=Clock.systemUTC();
    private final JdbcClient db=mock(JdbcClient.class);
    private final PeanutYieldService service=spy(new PeanutYieldService(null,null,null,null,
            new DemoScenarioService(clock),db,null,clock));

    @Test
    void rejectsYieldThatWouldRoundToZero() {
        assertThatThrownBy(()->service.calibrate(7,new PeanutYieldService.CalibrationRequest(null,new BigDecimal("0.004"),null)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error->assertThat(error.getStatusCode().value()).isEqualTo(400));
        verifyNoInteractions(db);
    }

    @Test
    void clampsErrorForExtremelyLowHarvest() {
        var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
        when(db.sql(anyString())).thenReturn(statement);
        var evaluation=mock(PeanutYieldEngine.Evaluation.class);
        when(evaluation.estimatedYieldKgPerMu()).thenReturn(new BigDecimal("250"));
        doReturn(evaluation).when(service).evaluate(7);
        assertThat(service.calibrate(7,new PeanutYieldService.CalibrationRequest(null,new BigDecimal("0.10"),null)))
                .isSameAs(evaluation);
        verify(statement).param("errorPct",new BigDecimal("-999.99"));
    }
}
