package com.peanut.module.agent;

import com.peanut.module.field.FieldVO;
import com.peanut.module.field.FieldWeather;
import com.peanut.module.field.PeanutYieldEngine;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class OperationsAgent {
    record Devices(long total, long online) {}
    record Preview(String action, BigDecimal coverage, BigDecimal waterM3PerTreatedMu, BigDecimal totalWaterM3,
                   BigDecimal calciumNitrateKg, BigDecimal solutionPct, String advisory, Devices controllers,
                   FieldWeather.SprayWindow sprayWindow) {}
    record Report(Preview proposedActionPreview, AgentStep step) {}
    private final JdbcClient jdbc;
    OperationsAgent(JdbcClient jdbc) { this.jdbc = jdbc; }
    Devices devices(long id) {
        return jdbc.sql("""
                SELECT count(*),count(*) FILTER (WHERE online) FROM irrigation_device
                WHERE field_id=:id AND status='active'
                """).param("id",id).query((r,n) -> new Devices(r.getLong(1),r.getLong(2))).single();
    }
    Report preview(FieldVO field, AgentStrategyMode mode, EconomistAgent.Option selected, Devices devices,
                      FieldWeather.SprayWindow spray) {
        long start = System.nanoTime();
        var plan=preview(field,mode,selected.action(),selected.coverage(),selected.condition(),devices,spray);
        var step = AgentStep.finish(start,"operations","农机作业调度专家","作业预览","info",
                selected.label() + "。" + plan.advisory(),java.util.Map.of("proposedActionPreview",plan),List.of());
        return new Report(plan,step);
    }

    Preview preview(FieldVO field,AgentStrategyMode mode,String action,BigDecimal coverage,String condition,
                    Devices devices,FieldWeather.SprayWindow spray) {
        BigDecimal quota = null, water = null, mass = null, concentration = null;
        String advisory = condition;
        if ("IRRIGATION_AND_CALCIUM".equals(action)) {
            quota = BigDecimal.valueOf(PeanutYieldEngine.DRIP_WATER_M3_PER_MU);
            var area = field.areaMu().multiply(coverage);
            water = quota.multiply(area);
            var caPerMu = jdbc.sql("""
                    SELECT (summary->>'total_cao_kg')::numeric / (summary->>'total_area_mu')::numeric
                    FROM prescription_map WHERE field_id=:id AND map_type='fertilize' AND status='confirmed'
                    AND jsonb_typeof(summary->'total_cao_kg')='number' AND (summary->>'total_area_mu')::numeric > 0
                    ORDER BY created_at DESC,id DESC LIMIT 1
                    """).param("id",field.id()).query(BigDecimal.class).optional();
            if (caPerMu.isPresent()) {
                var cap = mode == AgentStrategyMode.ECO_GREEN ? new BigDecimal("0.4") : new BigDecimal("0.5");
                mass = caPerMu.get().multiply(area).divide(new BigDecimal("0.26"),2,RoundingMode.DOWN)
                        .min(water.multiply(BigDecimal.TEN).multiply(cap)).setScale(2,RoundingMode.DOWN);
                concentration = mass.divide(water.multiply(BigDecimal.TEN),4,RoundingMode.CEILING);
                advisory = "按已确认处方 CaO 折算单次全水溶硝酸钙（CaO 26%），单独配液并冲洗管线，余量分次复核";
            } else advisory = "未确认补钙处方，先小水补墒，待核定水溶肥品种和用量后再称料";
            if (devices.online() == 0) advisory += "。当前未检测到在线水肥控制器，可人工启泵或先在设备页接入控制器";
        }
        return new Preview(action,coverage,quota,water,mass,concentration,advisory,devices,spray);
    }
}
