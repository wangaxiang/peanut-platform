package com.peanut.module.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.server.ResponseStatusException;

@Configuration
public class AuthHttp implements WebMvcConfigurer {
    private static final String USER = AuthHttp.class.getName() + ".user";
    private final AuthService auth;
    private final String knowledgeToken;
    AuthHttp(AuthService auth, @org.springframework.beans.factory.annotation.Value("${knowledge.admin-token:}") String knowledgeToken) {
        this.auth = auth;
        this.knowledgeToken = knowledgeToken;
    }

    public static boolean matchesKnowledgeToken(String configured, String supplied) {
        return !configured.isBlank() && supplied != null && java.security.MessageDigest.isEqual(
                configured.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                supplied.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static AuthService.User user(HttpServletRequest request) {
        return (AuthService.User) request.getAttribute(USER);
    }

    public static List<Long> fields(HttpServletRequest request) {
        var user = user(request);
        return user != null && user.scoped() ? user.fieldIds() : null;
    }

    public static void requireField(HttpServletRequest request, long id, boolean write) {
        var user = user(request);
        if (user == null) return;
        user.checkField(id);
        if (write && "VIEWER".equals(user.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账户只有地块读取权限");
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (!auth.enabled()) return true;
                var user = auth.bearer(request.getHeader("Authorization"));
                String uri = request.getRequestURI().substring(request.getContextPath().length());
                if (user == null && uri.matches("/api/knowledge/(?:chunks(?:/[0-9]+(?:/(?:enabled|reembed))?|/import(?:/file)?)?|documents(?:/[0-9]+(?:/(?:chunks|enabled))?|/batch-delete)?|imports(?:/[0-9a-fA-F-]{36}(?:/confirm)?)?|retrieve)")
                        && matchesKnowledgeToken(knowledgeToken, request.getHeader("X-Knowledge-Admin-Token"))) return true;
                if (user == null) throw AuthService.unauthorized();
                request.setAttribute(USER, user);
                if (!user.scoped()) return true;
                String path = request.getRequestURI().substring(request.getContextPath().length());
                if (path.indexOf(';') >= 0 || path.indexOf('%') >= 0) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无效的资源路径");
                }
                if ("GET".equals(request.getMethod()) && path.matches("/api/agent/(?:status|sessions(?:/[0-9a-fA-F-]{36}/turns)?)")
                        || "GET".equals(request.getMethod()) && path.equals("/api/agent/actions")
                        || "POST".equals(request.getMethod()) && path.matches("/api/agent/(?:chat/stream|vision-diagnose|actions/[0-9]+/(?:approve|reject))")) return true;
                if ("GET".equals(request.getMethod()) && path.matches("/api/agent/autonomy/(?:inbox|recent-broadcasts)")) return true;
                if ("OPERATOR".equals(user.role()) &&
                        ("PUT".equals(request.getMethod()) && path.matches("/api/agent/autonomy/policy/[0-9]+")
                         || "POST".equals(request.getMethod()) && (path.equals("/api/agent/autonomy/simulate-day")
                            || path.equals("/api/agent/autonomy/patrol-now")
                            || path.equals("/api/agent/actions/batch-approve")))) return true;
                if (path.equals("/api/agent/watchdogs") && "GET".equals(request.getMethod())) return true;
                if ("GET".equals(request.getMethod()) && path.matches("/api/agent/(?:briefing|value-audit|fields/[0-9]+/memories)")) return true;
                if (!"VIEWER".equals(user.role()) && (
                        "POST".equals(request.getMethod()) && path.matches("/api/agent/fields/[0-9]+/(?:memories|reflections/run)")
                        || ("PATCH".equals(request.getMethod()) || "DELETE".equals(request.getMethod()))
                        && path.matches("/api/agent/fields/[0-9]+/memories/[0-9]+"))) return true;
                if (!"VIEWER".equals(user.role()) && (
                        "POST".equals(request.getMethod()) && path.matches("/api/agent/watchdogs(?:/evaluate|/events/[0-9]+/acknowledge)?")
                        || ("PATCH".equals(request.getMethod()) || "DELETE".equals(request.getMethod()))
                        && path.matches("/api/agent/watchdogs/[0-9]+"))) return true;
                if (path.equals("/api/demo/scenario") && "GET".equals(request.getMethod())) return true;
                if (path.equals("/api/prescriptions") || path.startsWith("/api/prescriptions/")
                        || path.startsWith("/api/irrigation/")
                        || path.startsWith("/api/pest/")
                        || path.startsWith("/api/iot/")
                        || path.matches("/api/patrol/(?:devices|device-types|device-groups|maintenance)(?:/.*)?")
                        || path.matches("/api/patrol/(?:tasks|flights)(?:/[0-9]+(?:/(?:status|flights|trigger|image|ndvi/.*))?)?")
                        || path.matches("/api/knowledge/qa(?:/stream|/history(?:/[0-9]+)?)?")
                        || ("GET".equals(request.getMethod()) && path.matches("/api/knowledge/citations/(?:documents/)?[0-9]+"))) return true;
                if (path.matches("/api/reports/growth/[0-9]{1,18}(?:/pdf)?") && "GET".equals(request.getMethod())
                        || path.matches("/api/reports/growth/[0-9]{1,18}") && "POST".equals(request.getMethod()) && "OPERATOR".equals(user.role())) {
                    user.checkField(Long.parseLong(path.split("/")[4]));
                    return true;
                }
                if (path.matches("/api/fields(?:/stats|/map-metrics|/economics|/agronomy|/geocode(?:/reverse)?)?") && "GET".equals(request.getMethod())) return true;
                if ("PUT".equals(request.getMethod()) && "OPERATOR".equals(user.role())
                        && path.matches("/api/fields/[0-9]{1,18}/economics-profile")) {
                    user.checkField(Long.parseLong(path.split("/")[3]));
                    return true;
                }
                if (("GET".equals(request.getMethod()) && path.matches("/api/fields/[0-9]{1,18}/yield-evaluation"))
                        || ("POST".equals(request.getMethod()) && "OPERATOR".equals(user.role())
                        && path.matches("/api/fields/[0-9]{1,18}/yield-calibration"))) {
                    user.checkField(Long.parseLong(path.split("/")[3]));
                    return true;
                }
                if (path.matches("/api/fields/[0-9]{1,18}(?:/events(?:/[0-9]{1,18})?|/weather|/summary|/agronomy-radar|/storyboard)?")) {
                    user.checkField(Long.parseLong(path.split("/")[3]));
                    if ("GET".equals(request.getMethod()) || ("OPERATOR".equals(user.role()) && (!"DELETE".equals(request.getMethod()) || path.contains("/events/")))) return true;
                }
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账户无权执行此操作");
            }
        }).addPathPatterns("/api/**").excludePathPatterns("/api/auth/**");
    }
}
