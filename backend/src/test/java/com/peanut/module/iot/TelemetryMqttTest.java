package com.peanut.module.iot;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class TelemetryMqttTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test
    void parsesOffsetTimestampAndIdentity() throws Exception {
        var reading=TelemetryMqtt.parse(json.readTree("""
                {"messageId":"a","bootId":"b","sequence":4,"timestamp":"2026-11-29T09:10:00+08:00",
                 "metrics":{"soil_temp_c":19.5},"quality":{"soil_temp_c":"good"},"units":{"soil_temp_c":"°C"}}
                """),false);
        assertEquals(Instant.parse("2026-11-29T01:10:00Z"),reading.time());
        assertEquals(4L,reading.sequence());
        assertEquals("°C",reading.units().get("soil_temp_c"));
        assertFalse(reading.inferred());
    }

    @Test
    void preservesLegacyMoistureUnitAndTimestampIdentity() throws Exception {
        var payload=json.readTree("""
                {"timestamp":1795914600000,"metrics":{"soil_moisture":38.2},"battery":81}
                """);
        var reading=TelemetryMqtt.parse(payload,true);
        assertEquals(38.2,reading.metrics().get("soil_moisture_legacy_pct"));
        assertFalse(reading.metrics().containsKey("soil_moisture_vwc_pct"));
        assertEquals(reading.messageId(),TelemetryMqtt.parse(payload,true).messageId());
    }

    @Test
    void rejectsSequenceWithoutBootAndTextualMetrics() throws Exception {
        var missingBoot=json.readTree("{\"messageId\":\"x\",\"sequence\":1}");
        var stringMetric=json.readTree("{\"messageId\":\"x\",\"metrics\":{\"air_temp_c\":\"24.5\"}}");
        assertThrows(ResponseStatusException.class,()->TelemetryMqtt.parse(missingBoot,false));
        assertThrows(ResponseStatusException.class,()->TelemetryMqtt.parse(stringMetric,false));
    }
}
