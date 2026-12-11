package com.peanut.module.iot;

import java.util.Map;
import com.peanut.module.irrigation.IrrigationDeviceService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MqttAuthenticationController {
    private final TelemetryMqtt telemetry;

    private final IrrigationDeviceService irrigation;

    MqttAuthenticationController(TelemetryMqtt telemetry, IrrigationDeviceService irrigation) {
        this.telemetry = telemetry;
        this.irrigation = irrigation;
    }

    @PostMapping("/internal/mqtt/authenticate")
    Map<String,String> authenticate(@RequestBody Credentials credentials) {
        return Map.of("result",telemetry.authenticate(credentials.username(),credentials.clientId(),credentials.password())
                || irrigation.authenticate(credentials.username(),credentials.clientId(),credentials.password())
                ?"allow":"deny");
    }

    record Credentials(String username,String clientId,String password) {}
}
