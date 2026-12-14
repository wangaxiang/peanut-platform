package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.common.ApiResult;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agent")
class AgentClosureController {
    private final ProactiveBriefingService briefing;
    private final FieldMemoryService memories;
    private final AgentValueAuditService audit;
    AgentClosureController(ProactiveBriefingService briefing,FieldMemoryService memories,AgentValueAuditService audit) {
        this.briefing=briefing; this.memories=memories; this.audit=audit;
    }

    @GetMapping("/briefing")
    ApiResult<?> briefing(HttpServletRequest request) { return ApiResult.ok(briefing.read(request)); }

    @GetMapping("/value-audit")
    ApiResult<?> audit(@RequestParam(required=false) Long fieldId,HttpServletRequest request) {
        return ApiResult.ok(audit.read(fieldId,request));
    }

    @GetMapping("/fields/{fieldId}/memories")
    ApiResult<?> list(@PathVariable long fieldId,HttpServletRequest request) {
        return ApiResult.ok(memories.list(fieldId,request));
    }

    @PostMapping("/fields/{fieldId}/memories")
    ApiResult<?> create(@PathVariable long fieldId,@RequestBody JsonNode body,HttpServletRequest request) {
        return ApiResult.ok(Map.of("id",memories.create(fieldId,body,request)));
    }

    @PatchMapping("/fields/{fieldId}/memories/{id}")
    ApiResult<?> patch(@PathVariable long fieldId,@PathVariable long id,@RequestBody JsonNode body,HttpServletRequest request) {
        memories.patch(fieldId,id,body,request);
        return ApiResult.ok(Map.of("id",id));
    }

    @DeleteMapping("/fields/{fieldId}/memories/{id}")
    ApiResult<?> delete(@PathVariable long fieldId,@PathVariable long id,HttpServletRequest request) {
        memories.delete(fieldId,id,request);
        return ApiResult.ok(Map.of("deleted",id));
    }

    @PostMapping("/fields/{fieldId}/reflections/run")
    ApiResult<?> review(@PathVariable long fieldId,HttpServletRequest request) {
        return ApiResult.ok(memories.review(fieldId,request));
    }
}
