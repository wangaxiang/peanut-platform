package com.peanut.module.knowledge;

import com.peanut.module.iot.AgronomyTelemetry;
import java.time.Instant;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
class GrowthReportSensors {
    private final AgronomyTelemetry telemetry;

    GrowthReportSensors(AgronomyTelemetry telemetry) {
        this.telemetry=telemetry;
    }

    Map<String,Map<String,Double>> weeklyAverages(long fieldId, Instant from, Instant to) {
        return telemetry.soil(fieldId,from,to).stream().collect(Collectors.groupingBy(AgronomyTelemetry.Reading::source,
                Collectors.groupingBy(AgronomyTelemetry.Reading::metric,
                        Collectors.averagingDouble(AgronomyTelemetry.Reading::value))));
    }
}
