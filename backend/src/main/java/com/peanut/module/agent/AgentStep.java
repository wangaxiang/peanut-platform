package com.peanut.module.agent;

import java.util.List;

public record AgentStep(String agentKey, String agentName, String role, String status,
                        String summary, Object metrics, List<String> flags, long durationMs) {
    AgentStep withMemories(List<String> notes) {
        var enriched=new java.util.LinkedHashMap<String,Object>();
        if (metrics instanceof java.util.Map<?,?> data) data.forEach((k,v)->enriched.put(k.toString(),v));
        enriched.put("activeMemories",notes);
        return new AgentStep(agentKey,agentName,role,status,summary,enriched,flags,durationMs);
    }

    static AgentStep finish(long start, String key, String name, String role, String status,
                            String summary, Object metrics, List<String> flags) {
        return new AgentStep(key, name, role, status, summary, metrics, List.copyOf(flags),
                (System.nanoTime() - start) / 1_000_000);
    }
}
