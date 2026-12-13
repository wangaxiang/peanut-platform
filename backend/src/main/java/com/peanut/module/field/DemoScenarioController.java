package com.peanut.module.field;

import com.peanut.common.ApiResult;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/demo/scenario")
class DemoScenarioController {
    record Change(String code) {}
    private final DemoScenarioService scenarios;
    private final AuthService auth;
    private final org.springframework.context.ApplicationEventPublisher events;

    DemoScenarioController(DemoScenarioService scenarios,AuthService auth,org.springframework.context.ApplicationEventPublisher events) {
        this.scenarios=scenarios; this.auth=auth; this.events=events;
    }

    @GetMapping
    ApiResult<DemoScenarioService.Status> get() { return ApiResult.ok(scenarios.status()); }

    @PutMapping
    ApiResult<DemoScenarioService.Status> set(@RequestBody Change change,HttpServletRequest request) {
        var user=AuthHttp.user(request);
        if (auth.enabled() && (user==null || !"ADMIN".equals(user.role()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"仅管理员可切换演练情景");
        }
        var status=scenarios.activate(change.code());
        events.publishEvent(scenarios.snapshot());
        return ApiResult.ok(status);
    }
}
