package com.peanut.module.irrigation;

import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class IrrigationAccess {
    private final AuthService auth;

    IrrigationAccess(AuthService auth) {
        this.auth = auth;
    }

    void check(HttpServletRequest request, long field, boolean write) {
        var user = identity(request);
        if (user == null) return;
        AuthHttp.requireField(request, field, write);
        if (write && !Set.of("ADMIN", "OPERATOR").contains(user.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账户没有水肥设备写权限");
        }
    }

    List<Long> scope(HttpServletRequest request, Long field) {
        identity(request);
        if (field == null) return AuthHttp.fields(request);
        check(request, field, false);
        return List.of(field);
    }

    boolean admin(HttpServletRequest request) {
        var user = identity(request);
        return user == null || "ADMIN".equals(user.role());
    }

    String actor(HttpServletRequest request) {
        var user = identity(request);
        return user == null ? "local-admin" : user.username();
    }

    private AuthService.User identity(HttpServletRequest request) {
        var user = AuthHttp.user(request);
        if (user == null && auth.enabled()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录后访问水肥控制器");
        }
        return user;
    }
}
