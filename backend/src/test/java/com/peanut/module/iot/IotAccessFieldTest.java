package com.peanut.module.iot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class IotAccessFieldTest {
    @Test
    void sharedDeviceRespectsFieldScopeWithoutLookingUpNullInImmutableList() {
        var viewer=new IotAccess.Actor("viewer",IotAccess.Role.VIEWER,List.copyOf(List.of(7L)));
        assertThat(viewer.canAccessField(null)).isFalse();
        assertThat(viewer.canAccessField(7L)).isTrue();
        assertThat(viewer.canAccessField(8L)).isFalse();
        assertThatThrownBy(()->viewer.checkField(null)).isInstanceOfSatisfying(ResponseStatusException.class,
                error->assertThat(error.getStatusCode().value()).isEqualTo(403));
        var admin=new IotAccess.Actor("admin",IotAccess.Role.ADMIN,null);
        assertThat(admin.canAccessField(null)).isTrue();
    }
}
