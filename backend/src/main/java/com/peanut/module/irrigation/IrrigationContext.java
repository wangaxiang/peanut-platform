package com.peanut.module.irrigation;

import static com.peanut.module.irrigation.IrrigationDeviceService.bad;
import static com.peanut.module.irrigation.IrrigationDeviceService.missing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peanut.module.field.Agronomy;
import com.peanut.module.field.FieldOverview;
import com.peanut.module.field.FieldService;
import com.peanut.module.field.FieldWeather;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class IrrigationContext {
    private static final BigDecimal SAFE_CONCENTRATION=new BigDecimal("0.4");
    private static final BigDecimal QUOTA=new BigDecimal("12");
    record Field(long id,String name,BigDecimal areaMu,String growthStage,BigDecimal fieldCapacityVwc,
                 Agronomy.MoistureRange recommendedFcRange) {}
    record Moisture(Double vwcPct,Double relativeFcPct,String status,OffsetDateTime sampledAt,boolean fresh,String source) {}
    record Prescription(long id,long fieldId,String title,String mapType,String status,JsonNode summary) {}
    record PrescriptionSummary(long id,String title,String status,BigDecimal areaMu,IrrigationProtocol.Fertilizer nutrients) {}
    record Conversion(long prescriptionId,long fieldId,Long deviceId,List<Integer> zoneIds,String triggerType,String mode,
                      int durationMin,BigDecimal waterAmountM3,IrrigationProtocol.Fertilizer fertilizer,
                      BigDecimal areaMu,BigDecimal quotaM3PerMu,BigDecimal referenceWaterM3,BigDecimal fullDoseConcentrationPct,
                      int applicationCount,boolean hydraulicsConstrained,String advisory) {}
    record Context(Field field,Moisture moisture,IrrigationAgronomyGuard.Weather weather,IrrigationPolicyService.Policy policy,
                   List<IrrigationDeviceService.Device> devices,PrescriptionSummary latestPrescription,
                   IrrigationWaterLedger.Totals recent30Days) {}
    record Observation(Field field,Moisture moisture,IrrigationAgronomyGuard.Weather weather) {
        List<IrrigationAgronomyGuard.Guardrail> guards(IrrigationAgronomyGuard.Task task) {
            return IrrigationAgronomyGuard.evaluate(new IrrigationAgronomyGuard.Profile(field.growthStage(),moisture.relativeFcPct(),
                    !moisture.fresh() || !IrrigationAgronomyGuard.trustedForAdvice(moisture.source())),weather,task);
        }
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final FieldService fields;
    private final FieldOverview overview;
    private final FieldWeather weather;
    private final IrrigationDeviceService devices;
    private final IrrigationAccess access;
    private final IrrigationPolicyService policies;
    private final IrrigationWaterLedger ledger;
    private final Clock clock;

    IrrigationContext(JdbcClient jdbc,ObjectMapper json,FieldService fields,FieldOverview overview,FieldWeather weather,
                      IrrigationDeviceService devices,IrrigationAccess access,IrrigationPolicyService policies,
                      IrrigationWaterLedger ledger,Clock clock) {
        this.jdbc=jdbc; this.json=json; this.fields=fields; this.overview=overview; this.weather=weather;
        this.devices=devices; this.access=access; this.policies=policies; this.ledger=ledger; this.clock=clock;
    }

    Context get(HttpServletRequest request,long fieldId) {
        access.check(request,fieldId,false);
        var observation=observe(fieldId);
        var last=jdbc.sql("""
                SELECT id,field_id,title,map_type,status,summary FROM prescription_map
                WHERE field_id=:field AND map_type='fertilize' AND status IN ('draft','confirmed','executed')
                  AND CASE WHEN jsonb_typeof(summary->'total_area_mu')='number' THEN (summary->>'total_area_mu')::numeric>0 ELSE false END
                  AND jsonb_typeof(summary->'total_n_kg')='number' AND jsonb_typeof(summary->'total_p2o5_kg')='number'
                  AND jsonb_typeof(summary->'total_k2o_kg')='number' AND jsonb_typeof(summary->'total_cao_kg')='number'
                ORDER BY created_at DESC NULLS LAST,id DESC LIMIT 1
                """).param("field",fieldId).query(this::prescription).optional();
        return new Context(observation.field(),observation.moisture(),observation.weather(),policies.get(fieldId,false),
                devices.list(request,fieldId),last.map(p->new PrescriptionSummary(p.id(),p.title(),p.status(),
                        number(p.summary(),"total_area_mu"),nutrients(p.summary()))).orElse(null),
                ledger.totals(List.of(fieldId),clock.instant().atOffset(ZoneOffset.UTC).minusDays(30)));
    }

    Observation observe(long fieldId) {
        var f=fields.get(fieldId);
        var range=Agronomy.moistureRange(f.currentGrowthStage());
        var reading=overview.metrics(List.of(fieldId)).stream().findFirst().orElseThrow();
        var moisture=new Moisture(reading.moistureVwc(),reading.relativeFcPct(),
                reading.relativeFcPct()==null?null:range.status(reading.relativeFcPct()),reading.moistureAt(),
                "scenario".equals(reading.moistureSource()) || fresh(reading.moistureAt(),clock.instant()),reading.moistureSource());
        var now=weather.current(fieldId);
        var station=weather.stationWeather(fieldId);
        return new Observation(new Field(f.id(),f.name(),f.areaMu(),f.currentGrowthStage(),f.fieldCapacityVwc(),range),
                moisture,new IrrigationAgronomyGuard.Weather(now==null?null:now.value(),station.rainfallMm(),
                        weather.maxPrecipitationProbability48h(fieldId)));
    }

    static boolean fresh(OffsetDateTime sampledAt,Instant now) {
        return sampledAt!=null && !sampledAt.toInstant().isBefore(now.minusSeconds(1800))
                && !sampledAt.toInstant().isAfter(now);
    }

    Conversion fromPrescription(HttpServletRequest request,long id) {
        var row=jdbc.sql("SELECT id,field_id,title,map_type,status,summary FROM prescription_map WHERE id=:id")
                .param("id",id).query(this::prescription).optional().orElseThrow(()->missing("处方不存在"));
        access.check(request,row.fieldId(),false);
        if (!"fertilize".equals(row.mapType()) || !List.of("draft","confirmed","executed").contains(row.status())) {
            throw bad("仅可导入草稿、已确认或已完成的施肥处方");
        }
        var policy=policies.get(row.fieldId(),false);
        var active=devices.list(request,row.fieldId()).stream().filter(d->"active".equals(d.status())).toList();
        var preferred=active.stream().filter(d->Objects.equals(d.id(),policy.defaultIrrigationDeviceId())).findFirst()
                .orElseGet(()->active.stream().filter(IrrigationDeviceService.Device::online).findFirst().orElse(active.isEmpty()?null:active.getFirst()));
        int zoneCount=preferred==null?1:preferred.zoneCount();
        return convert(row,preferred==null?null:preferred.id(),zoneCount,preferred==null?new BigDecimal("60"):preferred.maxFlowLmin());
    }

    public static int durationMinutes(BigDecimal water,BigDecimal flow,int zoneCount) {
        var rate=flow.multiply(BigDecimal.valueOf(zoneCount)).movePointLeft(3);
        return Math.max(5,water.divide(rate,0,RoundingMode.CEILING).intValueExact());
    }

    static Conversion convert(Prescription row,Long device,int zoneCount,BigDecimal flow) {
        var area=number(row.summary(),"total_area_mu");
        if (area.signum()<=0) throw bad("处方缺少可用覆盖面积");
        var total=nutrients(row.summary());
        var reference=area.multiply(QUOTA);
        var rate=flow.multiply(BigDecimal.valueOf(zoneCount)).movePointLeft(3);
        var capacity=rate.multiply(BigDecimal.valueOf(180)).min(new BigDecimal("999999.99"));
        var water=reference.min(capacity).setScale(2,RoundingMode.DOWN);
        if (water.signum()<=0) throw bad("当前参数无法换算出有效的单次用水量");
        int duration=durationMinutes(water,flow,zoneCount);
        var concentration=concentration(total,water);
        int applications=concentration.divide(SAFE_CONCENTRATION,0,RoundingMode.CEILING).max(BigDecimal.ONE).intValueExact();
        var single=split(total,applications);
        if (concentration(single,water).compareTo(SAFE_CONCENTRATION)>0) {
            // Rounding each nutrient to cents can make the initially calculated split slightly too concentrated.
            int low=applications, high=applications;
            do { high=Math.multiplyExact(high,2); }
            while (concentration(split(total,high),water).compareTo(SAFE_CONCENTRATION)>0);
            while (high-low>1) {
                int middle=low+(high-low)/2;
                if (concentration(split(total,middle),water).compareTo(SAFE_CONCENTRATION)>0) low=middle;
                else high=middle;
            }
            applications=high;
            single=split(total,applications);
        }
        single=new IrrigationProtocol.Fertilizer(single.nKg(),single.pKg(),single.kKg(),single.caKg(),
                concentration(single,water).setScale(3,RoundingMode.HALF_UP));
        boolean constrained=capacity.compareTo(reference)<0;
        String recommendation=(applications>1?"建议分 "+applications+" 次随水追施。本次已按单次肥量预填。":"按本次建议肥量配比。")
                +(constrained?"当前机具单次用水能力低于地块参考定额，请分区核对覆盖面积。":"")
                +"如原处方含过磷酸钙等微溶基肥，滴灌追施请改用水溶性磷肥（如磷酸二氢钾或水溶一铵），避免堵塞滴头；浓度按纯养分预估，商品水溶肥实际投料浓度通常更高，请以产品标签为准。";
        return new Conversion(row.id(),row.fieldId(),device,IntStream.rangeClosed(1,zoneCount).boxed().toList(),
                "manual","fertigation",duration,water,single,area,QUOTA,reference.setScale(2,RoundingMode.HALF_UP),
                concentration.setScale(3,RoundingMode.HALF_UP),applications,constrained,recommendation);
    }

    static BigDecimal concentration(IrrigationProtocol.Fertilizer f,BigDecimal water) {
        return java.util.stream.Stream.of(f.nKg(),f.pKg(),f.kKg(),f.caKg()).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO,BigDecimal::add).divide(water.movePointRight(1),6,RoundingMode.CEILING);
    }

    private static IrrigationProtocol.Fertilizer split(IrrigationProtocol.Fertilizer total,int count) {
        return new IrrigationProtocol.Fertilizer(split(total.nKg(),count),split(total.pKg(),count),
                split(total.kKg(),count),split(total.caKg(),count),null);
    }
    private static BigDecimal split(BigDecimal value,int count) {
        return value.divide(BigDecimal.valueOf(count),2,RoundingMode.HALF_UP);
    }
    private static IrrigationProtocol.Fertilizer nutrients(JsonNode summary) {
        return new IrrigationProtocol.Fertilizer(number(summary,"total_n_kg"),number(summary,"total_p2o5_kg"),
                number(summary,"total_k2o_kg"),number(summary,"total_cao_kg"),null);
    }
    private static BigDecimal number(JsonNode summary,String key) {
        var value=summary.path(key);
        if (!value.isNumber() || value.decimalValue().signum()<0) throw bad("处方缺少有效的 "+key);
        return value.decimalValue();
    }
    private Prescription prescription(java.sql.ResultSet rs,int row) throws java.sql.SQLException {
        try { return new Prescription(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5),json.readTree(rs.getString(6))); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
