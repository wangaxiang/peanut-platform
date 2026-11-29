package com.peanut.module.iot;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class AlertEngineTest {
    private final Instant sampleTime=Instant.parse("2026-11-29T04:00:00Z");

    @Test
    void lowThresholdDoesNotRecoverInsideTheHysteresisBand() {
        var rule=rule("lt",30,40);
        assertTrue(AlertEngine.numeric(rule,sampleTime,25).breached());
        var middle=AlertEngine.numeric(rule,sampleTime,32);
        assertFalse(middle.breached());
        assertFalse(middle.recovered());
        assertTrue(AlertEngine.numeric(rule,sampleTime,40).recovered());
    }

    @Test
    void highThresholdIncludesEqualityAndRecoversAtTheLowerBoundary() {
        var rule=rule("gte",35,31);
        assertTrue(AlertEngine.numeric(rule,sampleTime,35).breached());
        assertFalse(AlertEngine.numeric(rule,sampleTime,34).recovered());
        assertTrue(AlertEngine.numeric(rule,sampleTime,31).recovered());
    }

    private static AlertRules.Rule rule(String comparison,double limit,double recovery) {
        return new AlertRules.Rule(1,"test","global",null,null,"metric_threshold","soil_temp_c",
                comparison,limit,recovery,5,30,"warning",true);
    }
}
