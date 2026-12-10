package com.peanut.module.iot;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.peanut.module.patrol.PatrolDevice;
import com.peanut.module.patrol.PatrolDeviceService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class DeviceOperationsControllerTest {
    private static final long ID=9;
    private static final String CREDENTIAL_EXISTS=
            "SELECT EXISTS (SELECT 1 FROM iot_device_credential WHERE device_id=:id AND enabled)";
    private static final String LOCK_DEVICE="SELECT id FROM patrol_device WHERE id=:id FOR UPDATE";
    private final IotAccess access=mock(IotAccess.class);
    private final IotCatalog catalog=mock(IotCatalog.class);
    private final JdbcClient jdbc=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    private final MockHttpServletRequest request=new MockHttpServletRequest();
    private DeviceOperationsController controller;

    @BeforeEach
    void setup() {
        var devices=mock(PatrolDeviceService.class);
        var device=mock(PatrolDevice.class);
        when(access.actor(request)).thenReturn(new IotAccess.Actor("admin",IotAccess.Role.ADMIN,List.of(7L)));
        when(devices.get(ID)).thenReturn(device);
        when(device.fieldId()).thenReturn(7L);
        when(device.status()).thenReturn("active");
        when(device.accessMode()).thenReturn("real");
        when(device.protocol()).thenReturn("mqtt");
        when(device.deviceSn()).thenReturn("UNIT-09");
        when(catalog.capabilities(ID)).thenReturn(List.of());
        when(jdbc.sql(CREDENTIAL_EXISTS).param("id",ID).query(Boolean.class).single()).thenReturn(true);
        clearInvocations(jdbc);
        controller=new DeviceOperationsController(null,access,devices,catalog,jdbc,null);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"mqttHost","broker.local");
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"mqttPort",1884);
    }

    @Test
    void readsExistingMqttConfigurationWithoutIssuingOrReturningASecret() {
        var response=controller.connection(request,ID);
        var guide=response.getBody().data();
        assertEquals("no-store",response.getHeaders().getCacheControl());
        assertEquals("broker.local",guide.host());
        assertEquals(1884,guide.port());
        assertEquals("peanut-device-UNIT-09",guide.clientId());
        assertEquals("UNIT-09",guide.username());
        assertEquals("iot/UNIT-09/telemetry",guide.telemetryTopic());
        assertEquals("iot/UNIT-09/status",guide.statusTopic());
        assertTrue(guide.hasCredential());
        assertEquals("<设备密钥>",guide.example().get("credential"));
        verify(jdbc).sql(CREDENTIAL_EXISTS);
        verifyNoMoreInteractions(jdbc);
        verify(catalog).capabilities(ID);
        verifyNoMoreInteractions(catalog);
    }

    @Test
    void initialIssuanceUnderLockRejectsAnExistingCredential() {
        var response=assertThrows(ResponseStatusException.class,()->controller.rotate(request,ID,true));
        assertEquals(HttpStatus.CONFLICT,response.getStatusCode());
        var order=inOrder(jdbc);
        order.verify(jdbc).sql(LOCK_DEVICE);
        order.verify(jdbc).sql(CREDENTIAL_EXISTS);
        verifyNoMoreInteractions(jdbc);
        verifyNoInteractions(catalog);
    }
}
