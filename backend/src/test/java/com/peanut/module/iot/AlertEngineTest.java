package com.peanut.module.iot;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.patrol.PatrolDevice;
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

    @Test
    void evaluatesDeviceStatusWhenBatteryAndSignalMetricsAreMissing() {
        var device=mock(PatrolDevice.class);
        var metrics=new ObjectMapper().createObjectNode();
        when(device.latestMetrics()).thenReturn(metrics);
        when(device.lastSeenAt()).thenReturn(sampleTime);
        when(device.batteryPct()).thenReturn(21d);
        when(device.signalStrengthPct()).thenReturn(18d);
        var battery=healthRule("low_battery","battery_pct");
        var signal=healthRule("low_signal","signal_strength_pct");
        var reading=AlertEngine.signal(battery,device,sampleTime.plusSeconds(1),60,null);
        assertTrue(reading.breached());
        assertEquals(sampleTime,reading.time());
        assertEquals(21d,reading.value());
        assertTrue(AlertEngine.signal(signal,device,sampleTime,60,null).breached());
        assertNull(AlertEngine.signal(battery,device,sampleTime.plusSeconds(60),60,null));

        metrics.putObject("battery_pct").put("value",45).put("quality","good")
                .put("timestamp",sampleTime.toString());
        assertTrue(AlertEngine.signal(battery,device,sampleTime,60,null).recovered());
    }

    @Test
    void productionAndSandboxRulesMatchOnlyTheirSource() {
        var device=mock(PatrolDevice.class);
        var production=healthRule("low_battery","battery_pct");
        var sandbox=new AlertRules.Rule(2,"sandbox","global",null,null,"low_battery",
                "battery_pct","lt",30d,40d,5,30,"warning",true,"simulated");
        when(device.accessMode()).thenReturn("real");
        assertTrue(AlertRules.matches(production,device));
        assertFalse(AlertRules.matches(sandbox,device));
        when(device.accessMode()).thenReturn("simulated");
        assertFalse(AlertRules.matches(production,device));
        assertTrue(AlertRules.matches(sandbox,device));
    }

    private static AlertRules.Rule healthRule(String kind,String metric) {
        return new AlertRules.Rule(1,"test","global",null,null,kind,metric,
                "lt",30d,40d,5,30,"warning",true,"real");
    }

    private static AlertRules.Rule rule(String comparison,double limit,double recovery) {
        return new AlertRules.Rule(1,"test","global",null,null,"metric_threshold","soil_temp_c",
                comparison,limit,recovery,5,30,"warning",true,"real");
    }
}
