package com.peanut.module.pest;

import java.util.Set;

final class PestAgronomicCheck {
    record Result(String status, String stage, String summary) {}

    private PestAgronomicCheck() {}

    static Result assess(String stage, Set<String> pests, Double confidence, String review,
            Double temperature, Double humidity, Double leafWetness, boolean rain, boolean consecutiveRain) {
        if ("未播种".equals(stage)) stage = "未设置播期";
        if ("rejected".equals(review)) return new Result("neutral", stage, "专家已判定为误报。");
        if (pests.isEmpty()) return new Result("neutral", stage, "本次未检出可核验目标。");
        if (early(stage) && (pests.contains("锈病") || pests.contains("白绢病"))) {
            return new Result("caution", stage, stage+"出现锈病或白绢病信号偏早，建议复核叶背孢子堆或茎基部菌丝。");
        }
        if ("收获期".equals(stage) && (pests.contains("叶斑病") || pests.contains("锈病"))) {
            return new Result("caution", stage, "收获期检出叶部病害，优先检查荚果腐烂、落果和采收时机。");
        }
        if (pests.contains("红蜘蛛") && humidity != null && humidity > 85 && consecutiveRain) {
            return new Result("caution", stage, "高湿且连续降雨预报与红蜘蛛偏好干热的条件有差异，建议核查叶背螨体和丝网。");
        }
        if (!"agreed".equals(review) && !"revised".equals(review) && confidence != null && confidence < .60) {
            return new Result("caution", stage, "最高置信度低于 60%，建议结合田间叶背、茎基部或虫体实况复核。");
        }
        boolean wet = atLeast(humidity, 80) || atLeast(leafWetness, 70) || rain;
        boolean middle = Set.of("花针期", "结荚期", "饱果期").contains(stage);
        if (middle && wet && atLeast(temperature, 18) && temperature <= 32
                && (pests.contains("叶斑病") || pests.contains("锈病") || pests.contains("白绢病"))) {
            return new Result("consistent", stage, "当前生育期及温湿条件与所检病害的常见发生条件吻合。");
        }
        if (pests.contains("红蜘蛛") && atLeast(temperature, 28) && humidity != null && humidity < 55 && !rain) {
            return new Result("consistent", stage, "当前偏热、空气偏干，与红蜘蛛的常见发生条件吻合。");
        }
        return new Result("caution", stage, "现有生育期和环境信息不足以确认农艺吻合，建议结合田间特征复核。");
    }

    static boolean contradicts(String stage, String pest, Double humidity, boolean consecutiveRain) {
        return (early(stage) && Set.of("锈病", "白绢病").contains(pest))
                || ("收获期".equals(stage) && Set.of("叶斑病", "锈病").contains(pest))
                || ("红蜘蛛".equals(pest) && humidity != null && humidity > 85 && consecutiveRain);
    }

    private static boolean early(String stage) {
        return "苗期".equals(stage) || "出苗期".equals(stage);
    }

    private static boolean atLeast(Double value, double threshold) {
        return value != null && value >= threshold;
    }
}
