package com.peanut.module.field;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.OptionalDouble;

public final class Agronomy {
    public static final String VWC_METRIC = "soil_moisture_vwc_pct";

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
        if (calibrated != null && recent(date, today)) return calibrated;
        if (sow == null || sow.isAfter(today)) return "未播种";
        if (gdd != null) return stageAt(gdd, 260, 620, 1050, 1520);
        return stageAt(ChronoUnit.DAYS.between(sow, today) * 125.0 / cycle, 25, 55, 85, 120);
    }

    private static String stageAt(double value, int flowering, int pod, int filling, int harvest) {
        if (value < flowering) return "苗期";
        if (value < pod) return "花针期";
        if (value < filling) return "结荚期";
        if (value < harvest) return "饱果期";
        return "收获期";
    }
}
