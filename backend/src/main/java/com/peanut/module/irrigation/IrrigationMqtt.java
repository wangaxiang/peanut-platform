package com.peanut.module.irrigation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.patrol.PatrolMqtt;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class IrrigationMqtt {
    record SimulatedCommand(long deviceId, IrrigationProtocol.Command command) {}
    private static final Logger LOG = LoggerFactory.getLogger(IrrigationMqtt.class);
    private final PatrolMqtt mqtt;
    private final ObjectMapper json;
    private final IrrigationStatusService status;
    private final ApplicationEventPublisher events;

    IrrigationMqtt(PatrolMqtt mqtt, ObjectMapper json, IrrigationStatusService status, ApplicationEventPublisher events) {
        this.mqtt = mqtt;
        this.json = json;
        this.status = status;
        this.events = events;
    }

    void publish(IrrigationDeviceService.Device device, IrrigationProtocol.Command command) {
        if (device.simulated()) {
            events.publishEvent(new SimulatedCommand(device.id(), command));
            return;
        }
        try {
            mqtt.publishIrrigation(device.deviceSn(),json.valueToTree(command));
        } catch (MqttException | JsonProcessingException cause) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"水肥控制器指令未获 MQTT 确认，请核对设备当前状态",cause);
        }
    }

    @EventListener
    public void receive(PatrolMqtt.IrrigationReceipt event) {
        try {
            var report = json.treeToValue(event.payload(),IrrigationProtocol.Receipt.class);
            status.onStatusReceived(event.serial(),report,false);
        } catch (JsonProcessingException invalid) {
            LOG.debug("Ignoring malformed irrigation status for {}",event.serial());
        }
    }
}
