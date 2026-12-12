package com.peanut.module.agent;

public enum AgentStrategyMode {
    BALANCED("稳健保产，优先处理高风险且净止损为正的作业"),
    COST_SAVER("优先低投入，仅在边际 ROI ≥ 3.5 且七天止损 ≥ 45 元/亩时干预"),
    ECO_GREEN("优先农艺调控与生物防治，控氮增钙，肥液浓度不超过 0.4%");

    public final String description;
    AgentStrategyMode(String description) { this.description = description; }
}
