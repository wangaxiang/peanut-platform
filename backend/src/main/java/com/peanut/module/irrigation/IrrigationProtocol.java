package com.peanut.module.irrigation;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class IrrigationProtocol {
    public static final String SERIAL = "[A-Za-z0-9_-]{1,64}";
    public static final String STATUS_TOPIC = "irrigation/+/status";
    private IrrigationProtocol() {}

    public record Fertilizer(BigDecimal nKg, BigDecimal pKg, BigDecimal kKg, BigDecimal caKg,
                             BigDecimal concentrationPct) {}
    public record Valve(int id, String name, boolean valve, BigDecimal flowLmin) {}
    public record ValveChange(int id, boolean valve) {}

    record Command(Long taskId, String action, List<Integer> zones, Integer durationMin, String mode,
                   Map<String, Integer> flushProfile, Fertilizer fertilizerConfig, Boolean valve) {
        Command(Long taskId, String action, List<Integer> zones, Integer durationMin, String mode,
                Fertilizer fertilizer, Boolean valve) {
            this(taskId, action, zones, durationMin, mode, Map.of("prePct",15,"fertPct",70,"postPct",15), fertilizer, valve);
        }
    }

    record Receipt(Long taskId, String phase, String stagePhase, Integer progressPct, List<Valve> zones,
                   BigDecimal totalWaterM3, BigDecimal ecUsCm, BigDecimal ph, BigDecimal pressureKpa,
                   Instant timestamp, String failureReason, JsonNode actualFertilizer) {}
}
