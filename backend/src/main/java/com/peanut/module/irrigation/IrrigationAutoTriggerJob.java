package com.peanut.module.irrigation;

import com.peanut.module.field.DemoScenarioService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class IrrigationAutoTriggerJob {
    private static final Logger LOG=LoggerFactory.getLogger(IrrigationAutoTriggerJob.class);
    private static final String SCHEDULED_INTERVAL="$"+"{irrigation.scheduled-scan-ms:60000}";
    private static final String SENSOR_INTERVAL="$"+"{irrigation.sensor-scan-ms:600000}";
    private final IrrigationTaskCatalog tasks;
    private final IrrigationPolicyService policies;
    private final IrrigationContext context;
    private final IrrigationCommands commands;
    private final DemoScenarioService scenarios;

    IrrigationAutoTriggerJob(IrrigationTaskCatalog tasks,IrrigationPolicyService policies,IrrigationContext context,IrrigationCommands commands,DemoScenarioService scenarios) {
        this.scenarios=scenarios;
        this.tasks=tasks; this.policies=policies; this.context=context; this.commands=commands;
    }

    @Scheduled(fixedDelayString=SCHEDULED_INTERVAL,initialDelayString=SCHEDULED_INTERVAL)
    public void dispatchDue() {
        for (var task:tasks.due()) {
            try { commands.runScheduled(task,policies.get(task.fieldId(),false),scenarios.live(()->context.observe(task.fieldId()))); }
            catch (ResponseStatusException rejected) { LOG.warn("Irrigation schedule {}: {}",task.id(),rejected.getReason()); }
            catch (RuntimeException error) { LOG.error("Irrigation schedule {} could not be evaluated",task.id(),error); }
        }
    }

    @Scheduled(fixedDelayString=SENSOR_INTERVAL,initialDelayString=SENSOR_INTERVAL)
    public void scanSensors() {
        if (scenarios.active()) return;
        scenarios.live(()->{
            for (var policy:policies.enabled()) {
                try { commands.runSensor(policy,context.observe(policy.fieldId())); }
                catch (ResponseStatusException rejected) { LOG.warn("Irrigation automation on field {}: {}",policy.fieldId(),rejected.getReason()); }
                catch (RuntimeException error) { LOG.error("Irrigation automation on field {} could not be evaluated",policy.fieldId(),error); }
            }
            return null;
        });
    }
}
