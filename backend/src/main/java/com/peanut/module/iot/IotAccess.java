package com.peanut.module.iot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import jakarta.servlet.http.HttpServletRequest;
import com.peanut.module.auth.AuthService;
import com.peanut.module.auth.AuthHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class IotAccess {
    static String monitoringSource(String source) {
        if (source==null || source.isBlank()) return "real";
        if ("all".equals(source)) return null;
        if (List.of("real","simulated").contains(source)) return source;
        throw IotCatalog.bad("数据来源无效");
    }

    public enum Role { VIEWER, OPERATOR, ADMIN }

    public record Actor(String name, Role role, List<Long> fields) {
        public void require(Role minimum) {
            if (role.ordinal() < minimum.ordinal()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前角色没有此操作权限");
            }
        }

        boolean canAccessField(Long fieldId) {
            return fields == null || (fieldId != null && fields.contains(fieldId));
        }

        public void checkField(Long fieldId) {
            if (!canAccessField(fieldId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前角色无法访问该地块");
            }
        }
    }

    private final AuthService auth;
    private final boolean legacy;
    private final String admin;
    private final String operator;
    private final String viewer;
    private final boolean localRead;
    private final boolean localWrite;
    private final List<Long> operatorFields;
    private final List<Long> viewerFields;

    IotAccess(AuthService auth, @Value("${iot.access.legacy-tokens:false}") boolean legacy, @Value("${iot.access.admin-token:}") String admin,
            @Value("${iot.access.operator-token:}") String operator, @Value("${iot.access.viewer-token:}") String viewer,
            @Value("${iot.access.anonymous-read:false}") boolean localRead,
            @Value("${iot.access.local-write:false}") boolean localWrite,
            @Value("${iot.access.operator-fields:}") String operatorFields,
            @Value("${iot.access.viewer-fields:}") String viewerFields) {
        this.auth = auth;
        this.legacy = legacy;
        this.admin = admin;
        this.operator = operator;
        this.viewer = viewer;
        this.localRead = localRead;
        this.localWrite = localWrite;
        this.operatorFields = fields(operatorFields);
        this.viewerFields = fields(viewerFields);
    }

    public Actor actor(HttpServletRequest request) {
        var user = AuthHttp.user(request);
        return user == null ? actor(request.getHeader("Authorization")) : actor(user);
    }

    Actor actor(String header) {
        var user = auth.bearer(header);
        if (user != null) return actor(user);
        if (header == null && localWrite && !auth.enabled()) return new Actor("本机开发",Role.ADMIN,null);
        if (header == null && localRead && !auth.enabled()) return new Actor("本机只读",Role.VIEWER,null);
        if (legacy && !auth.enabled() && header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            if (matches(admin,token)) return new Actor("设备管理员",Role.ADMIN,null);
            if (matches(operator,token)) return new Actor("设备运维",Role.OPERATOR,operatorFields);
            if (matches(viewer,token)) return new Actor("设备查看者",Role.VIEWER,viewerFields);
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请输入有效的设备访问令牌");
    }

    private static Actor actor(AuthService.User user) {
        return new Actor(user.username(), Role.valueOf(user.role()), user.scoped() ? user.fieldIds() : null);
    }

    private static boolean matches(String expected, String token) {
        return !expected.isBlank() && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    private static List<Long> fields(String input) {
        return Arrays.stream(input.split(",")).map(String::strip).filter(value -> !value.isEmpty())
                .map(Long::valueOf).distinct().toList();
    }
}
