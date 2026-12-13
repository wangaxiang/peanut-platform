package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.common.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agent/watchdogs")
class WatchdogController {
    private final WatchdogService watchdogs;
    WatchdogController(WatchdogService watchdogs) { this.watchdogs=watchdogs; }

    @GetMapping
    ApiResult<?> list(@RequestParam(required=false) Long fieldId,HttpServletRequest request) {
        return ApiResult.ok(watchdogs.list(fieldId,request));
    }

    @PostMapping
    ApiResult<?> create(@RequestBody JsonNode input,HttpServletRequest request) {
        return ApiResult.ok(Map.of("id",watchdogs.create(input,request)));
    }

    @PatchMapping("/{id}")
    ApiResult<?> patch(@PathVariable long id,@RequestBody JsonNode changes,HttpServletRequest request) {
        return ApiResult.ok(watchdogs.patch(id,changes,request));
    }

    @DeleteMapping("/{id}")
    ApiResult<?> delete(@PathVariable long id,HttpServletRequest request) {
        watchdogs.delete(id,request);
        return ApiResult.ok(Map.of("deleted",id));
    }

    @PostMapping("/evaluate")
    ApiResult<?> evaluate(HttpServletRequest request) {
        return ApiResult.ok(watchdogs.evaluate(request));
    }

    @PostMapping("/events/{eventId}/acknowledge")
    ApiResult<?> acknowledge(@PathVariable long eventId,HttpServletRequest request) {
        watchdogs.acknowledge(eventId,request);
        return ApiResult.ok(Map.of("acknowledged",eventId));
    }
}
