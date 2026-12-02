package com.peanut.module.iot;

import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MqttAuthenticationController {
    private final TelemetryMqtt telemetry;

    MqttAuthenticationController(TelemetryMqtt telemetry) { this.telemetry=telemetry; }

    @PostMapping("/internal/mqtt/authenticate")
    Map<String,String> authenticate(@RequestBody Credentials credentials) {
        return Map.of("result",telemetry.authenticate(credentials.username(),credentials.clientId(),credentials.password())
                ?"allow":"deny");
    }

    record Credentials(String username,String clientId,String password) {}
}
