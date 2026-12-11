package com.peanut.module.prescription;

import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class PrescriptionAccess {
    private final AuthService auth;

    PrescriptionAccess(AuthService auth) {
        this.auth=auth;
    }

    void check(HttpServletRequest request,long field,boolean write) {
        var user=identity(request);
        if (user==null) return;
        List<Long> fields=AuthHttp.fields(request);
        if (fields!=null && !fields.contains(field)
                || write && !Set.of("ADMIN","OPERATOR").contains(user.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"当前账户无权操作该地块处方");
        }
        AuthHttp.requireField(request,field,write);
    }

    List<Long> scope(HttpServletRequest request,Long field) {
        if (field==null) {
            identity(request);
            return AuthHttp.fields(request);
        }
        check(request,field,false);
        return List.of(field);
    }

    String actor(HttpServletRequest request) {
        var user=identity(request);
        return user==null ? "local-admin" : user.username();
    }

    boolean admin(HttpServletRequest request) {
        var user=AuthHttp.user(request);
        return user==null ? !auth.enabled() : "ADMIN".equals(user.role());
    }

    private AuthService.User identity(HttpServletRequest request) {
        var user=AuthHttp.user(request);
        if (user==null && auth.enabled()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"请登录后访问处方");
        }
        return user;
    }

    static ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,reason);
    }

    static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT,reason);
    }
}
