package com.peanut.module.agent;

import java.util.List;

public record AgentStep(String agentKey, String agentName, String role, String status,
                        String summary, Object metrics, List<String> flags, long durationMs) {
    static AgentStep finish(long start, String key, String name, String role, String status,
                            String summary, Object metrics, List<String> flags) {
        return new AgentStep(key, name, role, status, summary, metrics, List.copyOf(flags),
                (System.nanoTime() - start) / 1_000_000);
    }
}
