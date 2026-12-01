package com.peanut.module.auth;

import com.peanut.common.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    private static final String COOKIE = "refresh_token";
    private final AuthService auth;
    private final boolean secureCookie;

    AuthController(AuthService auth, @Value("${auth.secure-cookie:false}") boolean secureCookie) {
        this.auth = auth;
        this.secureCookie = secureCookie;
    }

    record Login(@NotBlank @Size(max=80) String username, @NotBlank @Size(max=72) String password) {}
    record Identity(boolean enabled, AuthService.User user) {}
    record Access(String accessToken, AuthService.User user) {}

    @PostMapping("/login")
    ResponseEntity<ApiResult<Access>> login(@Valid @RequestBody Login login, HttpServletRequest request) {
        requireSameOrigin(request);
        return signedIn(auth.login(login.username(), login.password()), request);
    }

    @PostMapping("/refresh")
    ResponseEntity<ApiResult<Access>> refresh(@CookieValue(name=COOKIE, required=false) String token,
                                             HttpServletRequest request) {
        requireSameOrigin(request);
        var result = auth.refresh(token);
        if (result == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO, request))
                    .body(ApiResult.fail(401, "会话已过期，请重新登录"));
        }
        return signedIn(result, request);
    }

    @PostMapping("/logout")
    ResponseEntity<ApiResult<Void>> logout(@CookieValue(name=COOKIE, required=false) String token,
                                           HttpServletRequest request) {
        requireSameOrigin(request);
        auth.logout(token);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO, request)).body(ApiResult.ok(null));
    }

    @GetMapping("/me")
    ResponseEntity<ApiResult<Identity>> me(HttpServletRequest request) {
        var user = auth.bearer(request.getHeader(HttpHeaders.AUTHORIZATION));
        if (auth.enabled() && request.getHeader(HttpHeaders.AUTHORIZATION) != null && user == null) throw AuthService.unauthorized();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResult.ok(new Identity(auth.enabled(), user)));
    }

    private ResponseEntity<ApiResult<Access>> signedIn(AuthService.Tokens tokens, HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie(tokens.refreshToken(), auth.remaining(tokens), request))
                .body(ApiResult.ok(new Access(tokens.accessToken(), tokens.user())));
    }

    private String cookie(String token, Duration lifetime, HttpServletRequest request) {
        return ResponseCookie.from(COOKIE, token).path("/api/auth").httpOnly(true).sameSite("Lax")
                .secure(secureCookie || request.isSecure()).maxAge(lifetime).build().toString();
    }

    private static void requireSameOrigin(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        if (!"1".equals(request.getHeader("X-Peanut-Auth")) || (site != null && !"same-origin".equals(site))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "会话操作必须由同源客户端发起");
        }
    }
}
