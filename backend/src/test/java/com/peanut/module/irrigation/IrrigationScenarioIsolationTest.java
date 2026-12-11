package com.peanut.module.irrigation;

import com.peanut.module.field.DemoScenarioService;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;

class IrrigationScenarioIsolationTest {
    @Test
    void skipsSensorScanBeforeReadingPoliciesOrDispatching() {
        var scenarios=mock(DemoScenarioService.class);
        var tasks=mock(IrrigationTaskCatalog.class);
        var policies=mock(IrrigationPolicyService.class);
        var context=mock(IrrigationContext.class);
        var commands=mock(IrrigationCommands.class);
        when(scenarios.active()).thenReturn(true);
        new IrrigationAutoTriggerJob(tasks,policies,context,commands,scenarios).scanSensors();
        verifyNoInteractions(tasks,policies,context,commands);
    }
}
