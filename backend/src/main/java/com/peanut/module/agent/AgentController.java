package com.peanut.module.agent;

import com.peanut.common.ApiResult;
import com.peanut.common.SseStreams;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.field.DemoScenarioService;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/agent")
class AgentController {
    private final AgriAgentOrchestrator agent;
    private final AgentRepository repo;
    private final DemoScenarioService scenarios;
    private final SseStreams streams = new SseStreams();

    AgentController(AgriAgentOrchestrator agent,AgentRepository repo,DemoScenarioService scenarios) {
        this.agent=agent; this.repo=repo; this.scenarios=scenarios;
    }
    @PreDestroy
    void stop() { streams.close(); }

    @GetMapping("/status")
    ApiResult<?> status() { return ApiResult.ok(agent.status()); }

    @PostMapping(path="/chat/stream",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> chat(@Valid @RequestBody AgriAgentOrchestrator.Chat chat,HttpServletRequest request) {
        var user = AuthHttp.user(request);
        var session = agent.prepare(chat,user);
        var snapshot = scenarios.snapshot();
        return streams.open(emit -> scenarios.with(snapshot,() -> {
            agent.stream(chat,session,AgentRepository.owner(user),emit);
            return null;
        }));
    }
    @GetMapping("/sessions")
    ApiResult<?> sessions(@RequestParam long fieldId,HttpServletRequest request) {
        return ApiResult.ok(repo.sessions(fieldId,AuthHttp.user(request)));
    }
    @GetMapping("/sessions/{sessionId}/turns")
    ApiResult<?> turns(@PathVariable UUID sessionId,HttpServletRequest request) {
        return ApiResult.ok(repo.turns(sessionId,AuthHttp.user(request)));
    }
}
