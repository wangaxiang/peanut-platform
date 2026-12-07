package com.peanut.module.pest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.TreeSet;

final class PestBoxes {
    private PestBoxes() {}

    static JsonNode validate(JsonNode input, Integer width, Integer height, ObjectMapper json) {
        if (input == null || input.isNull()) return null;
        if (!input.isArray() || input.size() > 1000) throw PestScanService.bad("expertBoxes 必须是最多 1000 项的数组");
        if (!input.isEmpty() && (width == null || height == null || width <= 0 || height <= 0))
            throw PestScanService.bad("原图尺寸缺失，无法校验目标框");
        var normalized = json.createArrayNode();
        for (JsonNode box : input) {
            String name = box.path("name").asText(), source = box.path("source").asText();
            int category = PestDatasetExporter.CLASSES.indexOf(name);
            String type = category < 4 ? "disease" : "insect";
            JsonNode coordinates = box.path("bbox");
            if (category < 0 || !type.equals(box.path("type").asText())
                    || !Set.of("ai_kept", "ai_adjusted", "expert_added").contains(source)
                    || !coordinates.isArray() || coordinates.size() != 4)
                throw PestScanService.bad("目标框类别、类型或来源无效");
            for (JsonNode coordinate : coordinates)
                if (!coordinate.isNumber() || !Double.isFinite(coordinate.asDouble()))
                    throw PestScanService.bad("目标框必须使用有限像素坐标");
            double x1=coordinates.get(0).asDouble(), y1=coordinates.get(1).asDouble();
            double x2=coordinates.get(2).asDouble(), y2=coordinates.get(3).asDouble();
            if (x1 < 0 || y1 < 0 || x2 > width || y2 > height || x2 <= x1 || y2 <= y1)
                throw PestScanService.bad("目标框超出原图或面积为零");
            var item = normalized.addObject().put("name", name).put("type", type).put("source", source);
            item.set("bbox", coordinates);
            item.put("areaRatio", (x2-x1)*(y2-y1)/((double) width*height));
        }
        return normalized;
    }

    static JsonNode effective(PestWorkbench.Detection item) {
        return item.expertBoxes() == null ? item.detections() : item.expertBoxes();
    }

    static String name(PestWorkbench.Detection item, JsonNode box) {
        return item.expertBoxes() == null && item.expertPestName() != null
                ? item.expertPestName() : box.path("name").asText();
    }

    static String primary(JsonNode boxes) {
        var sizes = new LinkedHashMap<String, Double>();
        boxes.forEach(box -> sizes.merge(box.path("name").asText(), box.path("areaRatio").asDouble(), Double::sum));
        return sizes.entrySet().stream().max(java.util.Map.Entry.comparingByValue())
                .map(java.util.Map.Entry::getKey).orElse(null);
    }

    static double ratio(JsonNode boxes, Integer width, Integer height) {
        if (width == null || height == null || width <= 0 || height <= 0) return 0;
        var boundaries = new TreeSet<Double>();
        for (var box : boxes) {
            var c = box.path("bbox");
            if (!validCoordinates(c)) continue;
            boundaries.add(Math.clamp(c.get(0).asDouble(), 0, width));
            boundaries.add(Math.clamp(c.get(2).asDouble(), 0, width));
        }
        double area = 0;
        Double left = null;
        for (double right : boundaries) {
            if (left != null) {
                var intervals = new java.util.ArrayList<double[]>();
                for (var box : boxes) {
                    var c = box.path("bbox");
                    if (validCoordinates(c) && c.get(0).asDouble() <= left && c.get(2).asDouble() >= right)
                        intervals.add(new double[]{Math.clamp(c.get(1).asDouble(), 0, height),
                                Math.clamp(c.get(3).asDouble(), 0, height)});
                }
                intervals.sort(Comparator.comparingDouble(i -> i[0]));
                double covered = 0, end = 0;
                for (var interval : intervals) {
                    covered += Math.max(0, interval[1] - Math.max(end, interval[0]));
                    end = Math.max(end, interval[1]);
                }
                area += covered * (right-left);
            }
            left = right;
        }
        return Math.min(1, area/((double) width*height));
    }

    private static boolean validCoordinates(JsonNode coordinates) {
        if (!coordinates.isArray() || coordinates.size() != 4) return false;
        for (var value : coordinates) if (!value.isNumber() || !Double.isFinite(value.asDouble())) return false;
        return true;
    }
}
