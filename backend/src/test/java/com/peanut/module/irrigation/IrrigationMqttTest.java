package com.peanut.module.irrigation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.iot.TelemetryMqtt;
import com.peanut.module.patrol.PatrolDeviceService;
import com.peanut.module.patrol.PatrolMqtt;
import java.util.UUID;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

class IrrigationMqttTest {
    @Test
    void usesOnlyIrrigationCommandTopicAndRoutesIrrigationStatus() throws Exception {
        var parser = new ObjectMapper();
        var events = mock(ApplicationEventPublisher.class);
        var telemetry = mock(TelemetryMqtt.class);
        var patrolDevices = mock(PatrolDeviceService.class);
        var transport = org.springframework.beans.BeanUtils.instantiateClass(PatrolMqtt.class.getDeclaredConstructors()[0],
                "tcp://127.0.0.1:1883","irrigation-test-"+UUID.randomUUID(),1,"","",".",
                parser,null,patrolDevices,telemetry,events);
        var client = mock(MqttClient.class);
        var unused = (MqttClient)ReflectionTestUtils.getField(transport,"client");
        unused.close();
        ReflectionTestUtils.setField(transport,"client",client);
        when(client.isConnected()).thenReturn(true);
        ReflectionTestUtils.invokeMethod(transport,"refreshSubscriptions");
        verify(client).subscribe("irrigation/+/status",1);

        var payload = parser.createObjectNode().put("taskId",15).put("action","start");
        ((PatrolMqtt)transport).publishIrrigation("controller-1",payload);
        var bytes = org.mockito.ArgumentCaptor.forClass(byte[].class);
        verify(client).publish(eq("irrigation/controller-1/cmd"),bytes.capture(),eq(1),eq(false));
        assertThat(parser.readTree(bytes.getValue())).isEqualTo(payload);
        verify(client,never()).publish(matches("(drone|prescription)/.*"),any(byte[].class),anyInt(),anyBoolean());

        var receipt = new MqttMessage(parser.writeValueAsBytes(parser.createObjectNode().put("taskId",15).put("phase","pre_flush")));
        ((PatrolMqtt)transport).messageArrived("irrigation/controller-1/status",receipt);
        verify(events).publishEvent(org.mockito.ArgumentMatchers.<Object>argThat(event -> event instanceof PatrolMqtt.IrrigationReceipt report
                && report.serial().equals("controller-1") && report.payload().path("taskId").asLong()==15));
        var retained = new MqttMessage(receipt.getPayload());
        retained.setRetained(true);
        ((PatrolMqtt)transport).messageArrived("irrigation/controller-1/status",retained);
        verifyNoMoreInteractions(events);
        verifyNoInteractions(patrolDevices,telemetry);
    }
}
