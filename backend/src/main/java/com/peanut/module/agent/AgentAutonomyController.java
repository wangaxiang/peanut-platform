package com.peanut.module.agent;

import com.peanut.common.ApiResult;
import com.peanut.module.auth.AuthHttp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/agent")
class AgentAutonomyController {
    record Simulation(@Positive Long fieldId) {}
    record BatchApproval(@NotNull @Size(min=1,max=50) List<@NotNull @Positive Long> actionIds) {}

    private final AgentAutonomyService autonomy;
    private final AgentActionService actions;

    AgentAutonomyController(AgentAutonomyService autonomy,AgentActionService actions) {
        this.autonomy=autonomy;
        this.actions=actions;
    }

    @GetMapping("/autonomy/recent-broadcasts")
    ApiResult<List<AgentAutonomyNotifier.Broadcast>> recent(@RequestParam(required=false) @Positive Long fieldId,
                                                           HttpServletRequest request) {
        if (fieldId!=null) AuthHttp.requireField(request,fieldId,false);
        return ApiResult.ok(autonomy.recentBroadcasts(fieldId==null?AuthHttp.fields(request):List.of(fieldId)));
    }

    @GetMapping("/autonomy/inbox")
    ApiResult<AgentAutonomyService.Inbox> inbox(@RequestParam @Positive long fieldId,HttpServletRequest request) {
        AuthHttp.requireField(request,fieldId,false);
        return ApiResult.ok(autonomy.inbox(fieldId));
    }

    @PutMapping("/autonomy/policy/{fieldId}")
    ApiResult<AgentAutonomyService.Policy> policy(@PathVariable long fieldId,
            @Valid @RequestBody AgentAutonomyService.PolicyUpdate body,HttpServletRequest request) {
        writer(request);
        AuthHttp.requireField(request,fieldId,true);
        return ApiResult.ok(autonomy.update(fieldId,body));
    }

    @PostMapping("/autonomy/patrol-now")
    ApiResult<AgentAutonomyService.DayResult> patrolNow(@Valid @RequestBody(required=false) Simulation body,
                                                        HttpServletRequest request) {
        writer(request);
        Long field=body==null?null:body.fieldId();
        if (field!=null) AuthHttp.requireField(request,field,true);
        return ApiResult.ok(autonomy.patrolNow(field,AuthHttp.fields(request)));
    }

    @PostMapping("/autonomy/simulate-day")
    ApiResult<AgentAutonomyService.DayResult> simulate(@Valid @RequestBody(required=false) Simulation body,
                                                       HttpServletRequest request) {
        writer(request);
        Long field=body==null?null:body.fieldId();
        if (field!=null) AuthHttp.requireField(request,field,true);
        return ApiResult.ok(autonomy.simulate(field,AuthHttp.fields(request)));
    }

    @PostMapping("/actions/batch-approve")
    ApiResult<AgentActionService.BatchResult> batch(@Valid @RequestBody BatchApproval body,HttpServletRequest request) {
        writer(request);
        return ApiResult.ok(actions.batchApprove(body.actionIds(),request));
    }

    private static void writer(HttpServletRequest request) {
        var user=AuthHttp.user(request);
        if (user!=null && !"ADMIN".equals(user.role()) && !"OPERATOR".equals(user.role()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"当前账户仅可查看托管状态");
    }
}
