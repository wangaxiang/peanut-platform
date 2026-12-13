package com.peanut.module.field;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class DemoScenarioServiceTest {
    private final Clock clock=Clock.fixed(Instant.parse("2026-12-11T07:00:00Z"),ZoneOffset.UTC);
    private final DemoScenarioService service=new DemoScenarioService(clock);
    private final ObjectMapper json=new ObjectMapper();

    @Test
    void switchesAllOptionsAndRestoresUnchangedLiveRows() {
        var live=new FieldOverview.Metrics(6,60d,"real",null,19d,"real",null,null,null,false,3,1,2,false,false,true,18d);
        var growth=new Agronomy.Growth("苗期","manual",22L,9L);
        assertThat(service.status().options()).extracting(DemoScenarioService.Option::code)
                .containsExactly("live","flowering_drought","pod_rain_lodging","filling_aflatoxin_harvest");
        assertThat(service.metrics(service.snapshot(),live,30d,json)).isSameAs(live);
        assertThat(service.growth(service.snapshot(),growth)).isSameAs(growth);
        for (var code:new String[]{"flowering_drought","pod_rain_lodging","filling_aflatoxin_harvest"}) {
            assertThat(service.activate(code).active()).isTrue();
            var scene=service.snapshot();
            var overlay=service.metrics(scene,live,30d,json);
            assertThat(overlay.moistureSource()).isEqualTo("scenario");
            assertThat(overlay.soilTempSource()).isEqualTo("scenario");
            assertThat(overlay.currentMoisture()).isNull();
            assertThat(overlay.moistureVwc()).isCloseTo(scene.fc*.3,within(.00001));
            assertThat(overlay.moistureStale()).isFalse();
            assertThat(overlay.ndviStale()).isFalse();
            assertThat(overlay.activeAlertCount()).isEqualTo(live.activeAlertCount());
            assertThat(service.growth(scene,growth).source()).isEqualTo("scenario");
            assertThat(service.days(scene)).hasSize(7);
            assertThat(service.live(service::active)).isFalse();
            assertThat(service.active()).isTrue();
        }
        assertThat(service.status().simulatedDate()).isEqualTo(LocalDate.of(2026,9,16));
        assertThat(service.activate("live").active()).isFalse();
        assertThat(service.metrics(service.snapshot(),live,30d,json)).isSameAs(live);
    }

    @Test
    void permitsLocalPreviewAndAdminButRejectsScopedWrites() {
        var auth=org.mockito.Mockito.mock(com.peanut.module.auth.AuthService.class);
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        var controller=new DemoScenarioController(service,auth,event->{});
        controller.set(new DemoScenarioController.Change("flowering_drought"),request);
        org.mockito.Mockito.when(auth.enabled()).thenReturn(true);
        String key=com.peanut.module.auth.AuthHttp.class.getName()+".user";
        request.setAttribute(key,new com.peanut.module.auth.AuthService.User(2,"viewer","VIEWER",java.util.List.of(6L)));
        assertThat(controller.get().data().code()).isEqualTo("flowering_drought");
        assertThatThrownBy(()->controller.set(new DemoScenarioController.Change("live"),request))
                .isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(403));
        request.setAttribute(key,new com.peanut.module.auth.AuthService.User(1,"admin","ADMIN",java.util.List.of()));
        assertThat(controller.set(new DemoScenarioController.Change("live"),request).data().active()).isFalse();
    }

    @Test
    void invalidCodeLeavesSelectionUnchangedAndRestartDefaultsToLive() {
        service.activate("pod_rain_lodging");
        assertThatThrownBy(()->service.activate("bogus")).isInstanceOf(ResponseStatusException.class);
        assertThat(service.status().code()).isEqualTo("pod_rain_lodging");
        assertThat(new DemoScenarioService(clock).status().code()).isEqualTo("live");
    }
}
