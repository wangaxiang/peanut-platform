package com.peanut.module.agent;

import com.peanut.module.auth.AuthHttp;
import com.peanut.module.field.*;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class ProactiveBriefingService {
    record Item(long fieldId,String fieldName,String growthStage,String riskLevel,String headline,
                BigDecimal avoidableLossYuanPerMu,String recommendedActionLabel,BigDecimal marginalRoi,
                long unreadWatchdogs,long activeIntervals,String suggestedPrompt) {}
    record Briefing(boolean calm,DemoScenarioService.Status scenario,int totalFieldCount,int riskFieldCount,List<Item> items) {}
    private final JdbcClient db;
    private final DemoScenarioService scenes;
    private final PeanutAgronomyRadar radar;
    private final PeanutYieldService yields;

    ProactiveBriefingService(JdbcClient db,DemoScenarioService scenes,PeanutAgronomyRadar radar,PeanutYieldService yields) {
        this.db=db; this.scenes=scenes; this.radar=radar; this.yields=yields;
    }

    Briefing read(HttpServletRequest request) {
        var scope=AuthHttp.fields(request);
        return scenes.with(scenes.snapshot(),()->{
            var scene=scenes.status();
            if (scope!=null && scope.isEmpty()) return new Briefing(true,scene,0,0,List.of());
            var query=db.sql("""
                    SELECT f.id,
                      (SELECT count(*) FROM agent_watchdog_event WHERE field_id=f.id AND NOT acknowledged AND scenario_key=:scene) unread,
                      (SELECT count(*) FROM agent_field_memory WHERE field_id=f.id AND active AND memory_type='PESTICIDE_INTERVAL'
                        AND (expires_at IS NULL OR expires_at>now())) intervals
                    FROM field f
                    """+(scope==null?"":" WHERE f.id IN (:ids)")+" ORDER BY f.id").param("scene",scene.code());
            if (scope!=null) query.param("ids",scope);
            var fields=query.query((r,n)->new long[]{r.getLong(1),r.getLong(2),r.getLong(3)}).list();
            var items=new ArrayList<Item>();
            for (var row:fields) {
                var report=radar.read(row[0]);
                var outlook=yields.evaluate(row[0]).sevenDayOutlook();
                var loss=outlook.avoidableLossYuanPerMu();
                boolean urgent="urgent_before_rain".equals(report.harvestWindow().status()) || "high".equals(report.aflatoxin().level());
                boolean warning="medium".equals(report.aflatoxin().level()) ||
                        Set.of("window_open","rain_wait").contains(report.growthControl().status());
                boolean cost=loss.compareTo(BigDecimal.valueOf(30))>=0;
                if (!urgent && !warning && !cost && row[1]==0) continue;
                String title=urgent || warning?report.priorityAction().title():cost?outlook.actionTitle():"哨兵命中，待复核";
                String level=urgent?"high":warning || cost?"medium":"info";
                items.add(new Item(row[0],report.fieldName(),report.growthStage(),level,title,loss,
                        outlook.actionTitle(),outlook.marginalRoi(),row[1],row[2],
                        "请会诊"+report.fieldName()+"，针对“"+title+"”给出本周操作和7日损益"));
            }
            items.sort(Comparator.comparing(Item::avoidableLossYuanPerMu).reversed());
            return new Briefing(items.isEmpty(),scene,fields.size(),items.size(),items.stream().limit(3).toList());
        });
    }
}
