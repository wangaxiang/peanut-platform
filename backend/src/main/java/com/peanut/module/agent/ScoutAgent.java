package com.peanut.module.agent;

import com.peanut.module.field.*;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class ScoutAgent {
    record Reading(FieldOverview.Metrics soil, String moistureLabel, FieldWeather.Observation air,
                   Double rainProbability48hPct, Double rain48hMm, FieldWeather.SprayWindow sprayWindow,
                   long untreatedPests, PeanutYieldEngine.Assimilation ndvi) {
        boolean rainRisk() {
            return rainProbability48hPct != null && rainProbability48hPct >= 60 || rain48hMm != null && rain48hMm >= 10;
        }
        boolean trustedSoil() {
            return !soil.moistureStale() && ("real".equals(soil.moistureSource()) || "scenario".equals(soil.moistureSource()));
        }
        boolean dry(String stage) {
            return trustedSoil() && soil.relativeFcPct() != null && soil.relativeFcPct() < Agronomy.moistureRange(stage).min();
        }
    }
    record Report(Reading data, AgentStep step) {}
    private final FieldOverview overview;
    private final FieldWeather weather;
    private final JdbcClient jdbc;

    ScoutAgent(FieldOverview overview, FieldWeather weather, JdbcClient jdbc) {
        this.overview = overview; this.weather = weather; this.jdbc = jdbc;
    }

    Report read(long id, PeanutYieldEngine.Evaluation baseline) {
        return read(id,baseline,false);
    }

    Report read(long id, PeanutYieldEngine.Evaluation baseline, boolean realOnly) {
        long start = System.nanoTime();
        var soil = overview.metrics(List.of(id)).getFirst();
        String source = switch (String.valueOf(soil.moistureSource())) {
            case "real" -> "实测"; case "scenario" -> "演练"; case "simulated" -> "模拟"; default -> "缺测";
        };
        long pests = jdbc.sql("""
                SELECT count(*) FROM pest_detection WHERE field_id=:id AND expert_status <> 'rejected'
                AND handling_status NOT IN ('treated','ignored') AND (NOT :realOnly OR NOT is_simulated)
                """).param("id",id).param("realOnly",realOnly).query(Long.class).single();
        var data = new Reading(soil, source, weather.current(id), weather.maxPrecipitationProbability48h(id),
                weather.precipitationMm48h(id), weather.sprayWindow(id), pests, baseline.assimilation());
        var hidden = baseline.assimilation().hiddenStressDetected();
        return new Report(data, AgentStep.finish(start,"scout","巡田感知专家","田间观测",hidden ? "warn" : "info",
                source + "墒情。" + baseline.assimilation().summary(), data, hidden ? List.of("hidden_stress") : List.of()));
    }
}
