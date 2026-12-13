package com.peanut.module.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.common.ApiResult;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.field.DemoScenarioService;
import com.peanut.module.prescription.PrescriptionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.pest.PestScanService;
import com.peanut.module.pest.PestWorkbench;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/agent")
class AgentVisionController {
    private final AgriAgentOrchestrator agent;
    private final AgentRepository repo;
    private final DemoScenarioService scenarios;
    private final PestScanService scans;
    private final PestWorkbench workbench;
    private final JdbcClient db;
    private final ObjectMapper json;

    AgentVisionController(AgriAgentOrchestrator agent, AgentRepository repo,
            DemoScenarioService scenarios, PestScanService scans, PestWorkbench workbench,
            JdbcClient db, ObjectMapper json) {
        this.agent=agent; this.repo=repo; this.scenarios=scenarios;
        this.scans=scans; this.workbench=workbench; this.db=db; this.json=json;
    }

    @PostMapping(value="/vision-diagnose", consumes="multipart/form-data")
    @Transactional(rollbackFor=IOException.class)
    public ApiResult<?> diagnose(@RequestParam long fieldId, @RequestParam MultipartFile file,
            @RequestParam(required=false) UUID sessionId, @RequestParam(required=false) AgentStrategyMode strategyMode,
            @RequestParam(defaultValue="诊断这张叶图") String message, HttpServletRequest request) throws IOException {
        long start=System.nanoTime();
        AuthHttp.requireField(request,fieldId,true);
        var user=AuthHttp.user(request);
        var chat=new AgriAgentOrchestrator.Chat(fieldId,sessionId,message,strategyMode);
        var session=agent.prepare(chat,user);
        var snapshot=scenarios.snapshot();
        long id=scans.upload(fieldId,file,null,null,null,null);
        var detection=workbench.get(request,id,false,false);
        var warnings=db.sql("""
                SELECT content FROM agent_field_memory WHERE field_id=:field AND active
                AND memory_type='PESTICIDE_INTERVAL' AND expires_at>now() ORDER BY expires_at DESC
                """).param("field",fieldId).query(String.class).list();
        var vision=json.createObjectNode().put("id",id).put("imageUrl",detection.imageUrl())
                .put("imageWidth",detection.imageWidth()).put("imageHeight",detection.imageHeight())
                .put("severity",detection.severity());
        vision.set("intervals",json.valueToTree(warnings));
        describe(vision,detection.detections());
        long turn=scenarios.with(snapshot,()->agent.consult(chat,session,AgentRepository.owner(user),
                (event,data)->{},vision,start));
        db.sql("UPDATE agent_turn SET input_modality='IMAGE',image_ref=:image WHERE id=:id")
                .param("image",detection.imageUrl()).param("id",turn).update();
        return ApiResult.ok(repo.turns(session.id(),user).stream()
                .filter(row -> row.required("id").longValue()==turn).findFirst().orElseThrow());
    }

    static void describe(ObjectNode vision,JsonNode boxes) {
        vision.set("detections",boxes);
        vision.put("targetCount",boxes.size());
        JsonNode top=null;
        for (var box:boxes) {
            if (box.path("name").asText("").isBlank()) continue;
            if (top==null || box.path("confidence").asDouble()>top.path("confidence").asDouble()) top=box;
        }
        if (top!=null) {
            String name=top.get("name").textValue();
            vision.put("topPestName",name).put("topPestCode",PrescriptionService.pestCode(name));
        }
    }
}
