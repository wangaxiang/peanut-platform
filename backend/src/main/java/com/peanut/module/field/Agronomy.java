package com.peanut.module.field;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

public final class Agronomy {
    public static final String VWC_METRIC = "soil_moisture_vwc_pct";
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final String HARVESTED = "已收获/休耕";
    private static final List<String> STAGES = List.of("播种期","出苗期","苗期","花针期","结荚期","饱果期","收获期");
    private static final MoistureRange SEEDLING_MOISTURE = new MoistureRange(40,60);
    private static final Map<String, MoistureRange> MOISTURE = Map.of(
            "苗期", SEEDLING_MOISTURE, "出苗期", SEEDLING_MOISTURE, "花针期", new MoistureRange(60,75),
            "结荚期", new MoistureRange(60,75), "饱果期", new MoistureRange(50,60),
            "收获期", new MoistureRange(45,60), "default", new MoistureRange(50,75));

    public record MoistureRange(int min,int max) {
        public String status(double fc) {
            return fc < min ? "偏旱" : fc > max ? "偏湿" : "墒情适宜";
        }
    }

    static Map<String, MoistureRange> moistureRanges() { return MOISTURE; }

    public static MoistureRange moistureRange(String stage) {
        return stage == null ? MOISTURE.get("default") : MOISTURE.getOrDefault(stage, MOISTURE.get("default"));
    }

    record Growth(String stage, String source, Long daysAfterSow, Long calibrationDaysRemaining) {}

    private Agronomy() {}

    public static OptionalDouble relativeFc(String metric, Double vwc, Double capacity) {
        if (!VWC_METRIC.equals(metric) || vwc == null || capacity == null
                || !Double.isFinite(vwc) || !Double.isFinite(capacity)
                || vwc < 0 || vwc > 100 || capacity < 10 || capacity > 60) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(vwc / capacity * 100);
    }

    static boolean recent(LocalDate date, LocalDate today) {
        return date != null && !date.isAfter(today) && !date.isBefore(today.minusDays(14));
    }

    static String stage(LocalDate sow, LocalDate today, int cycle, Double gdd, String calibrated, LocalDate date) {
        return growth(sow,today,cycle,gdd,calibrated,date,null).stage();
    }

    static Growth growth(LocalDate sow, LocalDate today, int cycle, Double gdd, String calibrated,
                         LocalDate date, LocalDate harvest) {
        if (sow == null || sow.isAfter(today)) {
            return new Growth("未播种","unsown",sow == null ? null : ChronoUnit.DAYS.between(sow,today),null);
        }
        if (harvest != null && !harvest.isBefore(sow) && !harvest.isAfter(today)) {
            return new Growth(HARVESTED,"harvest",ChronoUnit.DAYS.between(sow,harvest),null);
        }
        long days = ChronoUnit.DAYS.between(sow,today);
        boolean validCalibration = date != null && !date.isBefore(sow) && !date.isAfter(today)
                && calibrated != null && STAGES.contains(calibrated);
        if (validCalibration && recent(date,today)) {
            return new Growth(calibrated,"manual",days,14-ChronoUnit.DAYS.between(date,today));
        }
        boolean useGdd = days >= 14 && gdd != null;
        String computed = days < 7 ? "播种期" : days < 14 ? "出苗期"
                : useGdd ? stageAt(gdd * 125.0 / cycle, 260, 620, 1050, 1520)
                : stageAt(days * 125.0 / cycle, 25, 55, 85, 120);
        if (validCalibration && STAGES.indexOf(calibrated)>STAGES.indexOf(computed)) {
            return new Growth(calibrated,"calibration_floor",days,0L);
        }
        return new Growth(computed,useGdd?"gdd":"days",days,null);
    }

    private static String stageAt(double value, int flowering, int pod, int filling, int harvest) {
        if (value < flowering) return "苗期";
        if (value < pod) return "花针期";
        if (value < filling) return "结荚期";
        if (value < harvest) return "饱果期";
        return "收获期";
    }
}
