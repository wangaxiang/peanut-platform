package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

final class AgentToolCatalog {
    private static final Map<String,Object> TEXT=Map.of("type","string","minLength",1);
    private static final Map<String,Object> NUMBER=Map.of("type","number","minimum",0);
    private static final Map<String,Object> ID=Map.of("type","integer","minimum",1);
    private static final Map<String,Object> BOOL=Map.of("type","boolean");

    private static Map<String,Object> choice(String... values) {
        return Map.of("type","string","enum",List.of(values));
    }

    record Tool(String name,String description,String progress,Map<String,Map<String,Object>> properties,
                List<String> required) {
        Map<String,Object> schema() {
            return Map.of("type","function","function",Map.of("name",name,"description",description,
                    "parameters",Map.of("type","object","properties",properties,"required",required,"additionalProperties",false)));
        }

        boolean accepts(JsonNode args) {
            if (!args.isObject() || !required.stream().allMatch(args::hasNonNull)) return false;
            for (var entry:args.properties()) {
                var spec=properties.get(entry.getKey());
                var value=entry.getValue();
                if (spec==null) return false;
                boolean valid=switch (spec.get("type").toString()) {
                    case "boolean" -> value.isBoolean();
                    case "string" -> value.isTextual() && !value.textValue().isBlank()
                            && (!(spec.get("enum") instanceof List<?> options) || options.contains(value.textValue()));
                    case "number" -> value.isNumber() && value.decimalValue().signum()>=0;
                    case "integer" -> value.isIntegralNumber() && value.canConvertToLong()
                            && value.longValue()>=(int)spec.get("minimum")
                            && value.longValue()<=((Number)spec.getOrDefault("maximum",Long.MAX_VALUE)).longValue();
                    default -> false;
                };
                if (!valid) return false;
            }
            return true;
        }
    }

    private static Tool tool(String name,String description,String progress,Map<String,Map<String,Object>> properties,String... required) {
        return new Tool(name,description,progress,properties,List.of(required));
    }

    static final List<Tool> TOOLS=List.of(
        tool("get_field_live_status","查看花生档案、墒情、地温、三天天气、适药适飞窗、长势、设备和告警编号","查看地块实时墒情与天气",Map.of()),
        tool("get_recent_pests_and_events","查看14天内检出编号、复核情况、30天农事和生效中的安全间隔期","核对病虫害与农事记录",Map.of()),
        tool("search_agronomy_knowledge","检索花生农技资料，返回最多四条相关原文","检索花生农技资料",Map.of("query",TEXT),"query"),
        tool("evaluate_yield_and_economics","仅当用户询问产量、成本、是否划算或预算对比时估算观察和干预的差异，预算单位元/亩","估算亩产和投入",
                Map.of("budget_yuan_per_mu",NUMBER)),
        tool("plan_multi_field_schedule","按总预算（元）和泵时上限为有权限的多块田排班","核算各地块作业顺序",
                Map.of("total_budget_yuan",NUMBER,"max_pump_hours",NUMBER)),
        tool("locate_on_map","在农田一张图定位当前地块，可选长势、病虫、处方或设备图层","定位地块",
                Map.of("layer",choice("ndvi","pest","prescription","devices"))),
        tool("draft_irrigation_task","检查灌溉安全并起草清水或水肥任务。水量单位立方米/亩，时长单位分钟，如实标记大水要求","核对灌溉安全条件",
                Map.of("mode",choice("water_only","fertigation"),"water_m3_per_mu",NUMBER,
                "duration_min",Map.of("type","integer","minimum",5,"maximum",240),"mentions_heavy_irrigation",BOOL)),
        tool("draft_prescription_map","起草植保或补肥处方，植保应提供已识别病虫编码","核对处方与天气条件",
                Map.of("map_type",choice("spray","fertilize"),"target_pest_code",TEXT,"title",TEXT),"map_type"),
        tool("draft_patrol_mission","起草无人机航线和任务，起飞须人工确认","规划巡田航线",
                Map.of("purpose",TEXT,"task_name",TEXT,"auto_launch",BOOL)),
        tool("handle_alert","按告警编号起草确认或解决申请","核对告警状态",
                Map.of("alert_id",ID,"action",choice("acknowledge","resolve"),"note",TEXT),"alert_id","action"),
        tool("review_pest_detection","按检出编号起草认可或误报复核","核对待复核记录",
                Map.of("detection_id",ID,"status",choice("agreed","rejected"),"advice",TEXT),"detection_id","status"),
        tool("record_farm_events","按用户原话拆分已完成的农事并起草入账单","整理农事记录",Map.of("description",TEXT),"description"),
        tool("generate_growth_report","起草长势报告，日期格式为年-月-日，默认今天","准备长势报告",Map.of("report_date",TEXT,"title",TEXT)),
        tool("save_memory_or_watchdog","起草长期地块记忆或条件触发的哨兵规则","整理地块记忆或哨兵规则",
                Map.of("kind",choice("memory","watchdog"),"content",TEXT,"title",TEXT),"kind","content")
    );
    static final List<Map<String,Object>> SCHEMAS=TOOLS.stream().map(Tool::schema).toList();
}
