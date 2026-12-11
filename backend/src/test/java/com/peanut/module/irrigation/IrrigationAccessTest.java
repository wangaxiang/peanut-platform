package com.peanut.module.irrigation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class IrrigationAccessTest {
    @Test
    void distinguishesLocalPreviewFromAuthenticatedRolesAndScopes() {
        var service = mock(AuthService.class);
        var access = new IrrigationAccess(service);
        var request = new MockHttpServletRequest();
        access.check(request,10,true);
        assertThat(access.actor(request)).isEqualTo("local-admin");
        when(service.enabled()).thenReturn(true);
        assertThatThrownBy(() -> access.check(request,10,false)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(401));
        String key = AuthHttp.class.getName() + ".user";
        request.setAttribute(key,new AuthService.User(2,"viewer","VIEWER",List.of(10L)));
        access.check(request,10,false);
        assertThat(access.scope(request,null)).containsExactly(10L);
        assertThatThrownBy(() -> access.check(request,10,true)).isInstanceOf(ResponseStatusException.class);
        request.setAttribute(key,new AuthService.User(3,"operator","OPERATOR",List.of(10L)));
        access.check(request,10,true);
        assertThatThrownBy(() -> access.check(request,11,true)).isInstanceOf(ResponseStatusException.class);
        request.setAttribute(key,new AuthService.User(1,"admin","ADMIN",List.of()));
        access.check(request,11,true);
    }
}
