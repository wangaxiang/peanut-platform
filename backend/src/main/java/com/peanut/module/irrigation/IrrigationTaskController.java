package com.peanut.module.irrigation;

import com.peanut.common.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/irrigation")
class IrrigationTaskController {
    private final IrrigationCommands commands;
    private final IrrigationTaskCatalog tasks;
    private final IrrigationAccess access;
    private final IrrigationDeviceService devices;
    private final IrrigationContext context;
    private final IrrigationPolicyService policies;

    IrrigationTaskController(IrrigationCommands commands,IrrigationTaskCatalog tasks,IrrigationAccess access,
                             IrrigationDeviceService devices,IrrigationContext context,IrrigationPolicyService policies) {
        this.commands=commands; this.tasks=tasks; this.access=access; this.devices=devices; this.context=context; this.policies=policies;
    }

    @GetMapping("/context")
    ApiResult<?> context(HttpServletRequest request,@RequestParam long fieldId) {
        return ApiResult.ok(context.get(request,fieldId));
    }

    @PostMapping("/tasks")
    @ResponseStatus(HttpStatus.CREATED)
    ApiResult<?> create(HttpServletRequest request,@Valid @RequestBody IrrigationCommands.Request body) {
        return ApiResult.ok(commands.create(request,body));
    }

    @GetMapping("/tasks")
    ApiResult<?> list(HttpServletRequest request,@RequestParam(required=false) Long fieldId,
                      @RequestParam(required=false) Long deviceId,@RequestParam(required=false) String status,
                      @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) {
        if (status!=null && status.isBlank()) status=null;
        if (page<0 || size<1 || size>100 || status!=null && !Set.of("pending","running","paused","done","cancelled","failed").contains(status))
            throw IrrigationDeviceService.bad("任务状态或分页参数无效");
        var scope=access.scope(request,fieldId);
        if (deviceId!=null) devices.detail(request,deviceId);
        return ApiResult.ok(tasks.list(scope,deviceId,status,page,size));
    }

    @PostMapping("/tasks/{id}/cancel")
    ApiResult<?> cancel(HttpServletRequest request,@PathVariable long id) {
        commands.cancel(request,id);
        return ApiResult.ok(tasks.require(id));
    }

    @PostMapping("/devices/{id}/control")
    ApiResult<?> control(HttpServletRequest request,@PathVariable long id,@Valid @RequestBody IrrigationCommands.Control control) {
        commands.control(request,id,control);
        return ApiResult.ok(devices.detail(request,id));
    }

    @PutMapping("/fields/{fieldId}/policy")
    ApiResult<?> policy(HttpServletRequest request,@PathVariable long fieldId,@Valid @RequestBody IrrigationPolicyService.Edit policy) {
        return ApiResult.ok(policies.update(request,fieldId,policy));
    }

    @GetMapping("/from-prescription/{prescriptionId}")
    ApiResult<?> fromPrescription(HttpServletRequest request,@PathVariable long prescriptionId) {
        return ApiResult.ok(context.fromPrescription(request,prescriptionId));
    }

    @GetMapping("/events")
    ApiResult<?> events(HttpServletRequest request,@RequestParam(required=false) Long fieldId,
                        @RequestParam(required=false) Long deviceId,@RequestParam(defaultValue="20") int limit) {
        if (limit<1 || limit>100) throw IrrigationDeviceService.bad("日志条数须在 1–100 之间");
        var scope=access.scope(request,fieldId);
        if (deviceId!=null) devices.detail(request,deviceId);
        return ApiResult.ok(tasks.events(scope,deviceId,limit));
    }
}
