package com.peanut.module.irrigation;

import com.peanut.module.field.Agronomy;
import com.peanut.module.field.DemoScenarioService;
import com.peanut.module.field.FieldOverview;
import com.peanut.module.field.FieldService;
import com.peanut.module.field.FieldWeather;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

@Component
public class IrrigationAgronomyGuard {
    public record Profile(String growthStage, Double relativeFcPct, boolean moistureStale) {}
    public record Weather(Double temperatureC, Double rainfallMm, Double maxPrecipitationProbability48hPct) {}
    public record Task(String mode, int durationMin, BigDecimal waterAmountM3, IrrigationProtocol.Fertilizer fertilizer) {}
    public record Guardrail(String level, String code, String message) {}

    private final FieldService fields;
    private final FieldOverview overview;
    private final FieldWeather weather;
    private final DemoScenarioService scenarios;

    IrrigationAgronomyGuard(FieldService fields, FieldOverview overview, FieldWeather weather,DemoScenarioService scenarios) {
        this.scenarios=scenarios;
        this.fields = fields;
        this.overview = overview;
        this.weather = weather;
    }

    List<Guardrail> evaluateForDevice(long fieldId,Task task,boolean simulated) {
        return simulated ? evaluate(fieldId,task) : scenarios.live(()->evaluate(fieldId,task));
    }

    public List<Guardrail> evaluate(long fieldId, Task task) {
        var field = fields.get(fieldId);
        var metrics = overview.metrics(List.of(fieldId)).stream().findFirst().orElseThrow();
        var current = weather.current(fieldId);
        var station = weather.stationWeather(fieldId);
        var profile = new Profile(field.currentGrowthStage(), metrics.relativeFcPct(),
                metrics.moistureStale() || !trustedForAdvice(metrics.moistureSource()));
        var conditions = new Weather(current == null ? null : current.value(), station.rainfallMm(),
                weather.maxPrecipitationProbability48h(fieldId));
        return evaluate(profile, conditions, task);
    }

    static boolean trustedForAdvice(String source) {
        return "real".equals(source) || "scenario".equals(source);
    }

    public static List<Guardrail> evaluate(Profile field, Weather weather, Task task) {
        var guards = new ArrayList<Guardrail>();
        String stage = field.growthStage();
        var range = Agronomy.moistureRange(stage);
        Double temperature = weather.temperatureC();
        if (temperature == null) {
            guards.add(new Guardrail("warn", "temperature_unavailable", "当前气温暂无，请现场核对后再开启露地灌溉。"));
        } else if (temperature <= 0) {
            guards.add(new Guardrail("block", "freeze", "当前气温 ≤ 0°C，暂停露地滴灌，防止冻管和冻苗。"));
        } else if (temperature <= 10) {
            guards.add(new Guardrail("warn", "low_temp", "当前气温偏低，请核对地温和管路条件，建议回暖后灌溉。"));
        }
        if (stage != null && (stage.contains("收获") || stage.contains("休耕"))) {
            guards.add(new Guardrail("block", "harvest", "收获期、已收获或休耕地块暂停作物灌溉。"));
        }
        if (field.relativeFcPct() != null) {
            if (field.moistureStale()) {
                guards.add(new Guardrail("warn", "moisture_unverified", "当前墒情已过期或来自模拟设备，请现场复核。"));
            } else if ("饱果期".equals(stage) && field.relativeFcPct() > 65) {
                guards.add(new Guardrail("warn", "wet_full_pod", "饱果期控水防烂果与黄曲霉，当前墒情偏高，不建议继续灌溉。"));
            } else if (!"饱果期".equals(stage) && field.relativeFcPct() > range.max()) {
                guards.add(new Guardrail("warn", "wet_soil", "当前墒情超过生育期适宜上限 " + range.max() + "% FC，建议顺延灌溉。"));
            }
        }
        if (weather.rainfallMm() != null && weather.rainfallMm() > 0
                || weather.maxPrecipitationProbability48hPct() != null && weather.maxPrecipitationProbability48hPct() >= 60) {
            guards.add(new Guardrail("warn", "rain_skip", "正在降雨或未来 48 小时预报有明显降水，建议顺延节水。"));
        }
        if ("fertigation".equals(task.mode())) {
            var fertilizer = task.fertilizer();
            var concentration = fertilizer == null ? null : fertilizer.concentrationPct();
            if (concentration == null || concentration.signum() < 0) {
                guards.add(new Guardrail("block", "concentration_missing", "水肥同施需填写肥液浓度。"));
            } else {
                if (task.waterAmountM3() != null && task.waterAmountM3().signum() > 0) {
                    BigDecimal mass = Stream.of(fertilizer.nKg(),fertilizer.pKg(),fertilizer.kKg(),fertilizer.caKg())
                            .filter(java.util.Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
                    concentration = concentration.max(mass.divide(task.waterAmountM3().scaleByPowerOfTen(1), MathContext.DECIMAL64));
                }
                if (concentration.compareTo(new BigDecimal("0.8")) > 0) {
                    guards.add(new Guardrail("block", "fertilizer_burn", "肥液浓度超过 0.8%，有严重烧根风险。"));
                } else if (concentration.compareTo(new BigDecimal("0.5")) > 0) {
                    guards.add(new Guardrail("warn", "fertilizer_concentration", "肥液浓度超过 0.5%，请核对配比并适度稀释。"));
                }
            }
        }
        if (task.durationMin() > 180) {
            guards.add(new Guardrail("warn", "long_duration", "单次作业超过 180 分钟，请核对需水量，防止漫灌。"));
        }
        if (guards.isEmpty()) {
            guards.add(new Guardrail("ok", "moisture_range", "当前生育期适宜墒情 " + range.min() + "–" + range.max() + "% FC。"));
        }
        return List.copyOf(guards);
    }
}
