package com.peanut.module.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.handler.MappedInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

class AuthHttpTest {
    private final AuthService auth=mock(AuthService.class);

    @Test
    void agronomyAndYieldRoutesEnforceRoleAndFieldScope() throws Exception {
        when(auth.enabled()).thenReturn(true);
        for (String role:List.of("VIEWER","OPERATOR","ADMIN")) {
            when(auth.bearer("Bearer jwt")).thenReturn(new AuthService.User(1,role,role,List.of(7L)));
            assertThat(allowed("GET","/api/fields/agronomy")).isTrue();
            assertThat(allowed("GET","/api/fields/7/yield-evaluation")).isTrue();
            if ("ADMIN".equals(role)) {
                assertThat(allowed("GET","/api/fields/8/yield-evaluation")).isTrue();
            } else {
                forbidden("GET","/api/fields/8/yield-evaluation");
                forbidden("POST","/api/fields/8/yield-calibration");
            }
            if ("VIEWER".equals(role)) forbidden("POST","/api/fields/7/yield-calibration");
            else assertThat(allowed("POST","/api/fields/7/yield-calibration")).isTrue();
        }
    }

    @Test
    void previewKeepsYieldRoutesAvailable() throws Exception {
        assertThat(allowed("GET","/api/fields/agronomy")).isTrue();
        assertThat(allowed("POST","/api/fields/7/yield-calibration")).isTrue();
    }

    @Test
    void autonomyRoutesKeepInboxReadableAndLimitWrites() throws Exception {
        when(auth.enabled()).thenReturn(true);
        for (String role:List.of("VIEWER","OPERATOR","ADMIN")) {
            when(auth.bearer("Bearer jwt")).thenReturn(new AuthService.User(1,role,role,List.of(7L)));
            assertThat(allowed("GET","/api/agent/autonomy/inbox")).isTrue();
            for (String path:List.of("/api/agent/autonomy/simulate-day","/api/agent/autonomy/patrol-now","/api/agent/actions/batch-approve")) {
                if ("VIEWER".equals(role)) forbidden("POST",path);
                else assertThat(allowed("POST",path)).isTrue();
            }
            if ("VIEWER".equals(role)) forbidden("PUT","/api/agent/autonomy/policy/7");
            else assertThat(allowed("PUT","/api/agent/autonomy/policy/7")).isTrue();
        }
    }

    private void forbidden(String method,String path) {
        assertThatThrownBy(()->allowed(method,path)).isInstanceOfSatisfying(ResponseStatusException.class,
                error->assertThat(error.getStatusCode().value()).isEqualTo(403));
    }

    private boolean allowed(String method,String path) throws Exception {
        var registry=new InterceptorRegistry() {
            MappedInterceptor authInterceptor() { return (MappedInterceptor)getInterceptors().getFirst(); }
        };
        new AuthHttp(auth,"").addInterceptors(registry);
        var request=new MockHttpServletRequest(method,path);
        request.addHeader("Authorization","Bearer jwt");
        return registry.authInterceptor().getInterceptor().preHandle(request,new MockHttpServletResponse(),new Object());
    }
}
