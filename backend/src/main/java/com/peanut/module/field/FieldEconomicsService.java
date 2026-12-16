package com.peanut.module.field;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class FieldEconomicsService {
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final BigDecimal MAX_PRICE = new BigDecimal("999999.99");
    private static final List<String> NOTES = List.of(
            "用水按完工实灌量，肥料按折纯养分单价。水肥任务与已完工施肥处方关联时，肥费仅计一次。",
            "农事快记优先采用实付金额。未报费用的独立施药按整田估算，完工处方按覆盖面积估算。",
            "基础农事按统计面积计入一次，可将单价设为零以仅查看变动作业成本。",
            "节本来自处方估算及降雨避灌。预计亩产值按目标干果亩产与参考收购价测算，尚未结算。");

    public record Profile(BigDecimal waterYuanPerM3, BigDecimal fertilizerYuanPerKgPure,
                          BigDecimal pesticideYuanPerMu, BigDecimal baseFarmingYuanPerMu,
                          BigDecimal targetYieldKgPerMu, BigDecimal peanutPriceYuanPerKg) {}
    private static final Profile DEFAULT = new Profile(new BigDecimal("1.20"), new BigDecimal("7.50"),
            new BigDecimal("32.00"), new BigDecimal("360.00"), new BigDecimal("350.00"), new BigDecimal("8.60"));

    public record Totals(BigDecimal totalAreaMu, BigDecimal totalWaterM3, BigDecimal waterCostYuan,
                         BigDecimal fertilizerCostYuan, BigDecimal pesticideCostYuan, BigDecimal baseFarmingCostYuan,
                         BigDecimal totalInputYuan, BigDecimal precisionSavingYuan, BigDecimal expectedRevenueYuan,
                         BigDecimal rainSkipSavedWaterM3) {}
    public record PerMu(BigDecimal totalInputPerMu, BigDecimal baseCostPerMu, BigDecimal fertilizerCostPerMu,
                        BigDecimal pesticideCostPerMu, BigDecimal waterCostPerMu, BigDecimal precisionSavingPerMu,
                        BigDecimal expectedRevenuePerMu, BigDecimal expectedNetProfitPerMu, BigDecimal traditionalNetProfitPerMu) {}
    public record Cost(String key, String label, BigDecimal totalYuan, BigDecimal perMuYuan, BigDecimal sharePct) {}
    public record FieldResult(long fieldId, String fieldName, Totals totals, PerMu perMu, boolean hasSimulatedData) {}
    public record Report(int days, Profile profile, Profile defaultProfile, Totals totals, PerMu perMu,
                         List<Cost> breakdown, List<FieldResult> byField, boolean hasSimulatedData, List<String> notes) {}

    record Usage(long id, String name, BigDecimal area, Profile profile, BigDecimal water, BigDecimal pureKg,
                 BigDecimal sprayMu, BigDecimal prescriptionSaving, BigDecimal rainSaved, boolean simulated,
                 BigDecimal paidWater,BigDecimal paidFertilizer,BigDecimal paidSpray,BigDecimal paidOther) {
        Usage(long id,String name,BigDecimal area,Profile profile,BigDecimal water,BigDecimal pureKg,BigDecimal sprayMu,
              BigDecimal prescriptionSaving,BigDecimal rainSaved,boolean simulated) {
            this(id,name,area,profile,water,pureKg,sprayMu,prescriptionSaving,rainSaved,simulated,
                    BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO);
        }
        Totals calculate() {
            var waterCost = rounded(water.multiply(profile.waterYuanPerM3()).add(paidWater));
            var fertilizer = rounded(pureKg.multiply(profile.fertilizerYuanPerKgPure()).add(paidFertilizer));
            var pesticide = rounded(sprayMu.multiply(profile.pesticideYuanPerMu()).add(paidSpray));
            var base = rounded(area.multiply(profile.baseFarmingYuanPerMu()).add(paidOther));
            return new Totals(area, water, waterCost, fertilizer, pesticide, base,
                    waterCost.add(fertilizer).add(pesticide).add(base),
                    rounded(prescriptionSaving.add(rainSaved.multiply(profile.waterYuanPerM3()))),
                    rounded(area.multiply(profile.targetYieldKgPerMu()).multiply(profile.peanutPriceYuanPerKg())), rainSaved);
        }
    }

    private final JdbcClient jdbc;
    private final Clock clock;

    FieldEconomicsService(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock.withZone(Agronomy.ZONE);
    }

    public Report read(Long id, List<Long> authorized, int days) {
        if (days < 30 || days > 365)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "统计时段须为 30–365 天");
        if (authorized != null && (authorized.isEmpty() || id != null && !authorized.contains(id))) {
            if (id != null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账户无权访问该地块");
            return summarize(days, null, List.of());
        }
        var now = OffsetDateTime.now(clock);
        String scope = id != null ? "f.id=:id" : authorized == null ? "TRUE" : "f.id IN (:authorized)";
        var statement = jdbc.sql(SQL.formatted(scope)).param("from", now.minusDays(days)).param("through", now)
                .param("fromDate", now.minusDays(days).toLocalDate()).param("throughDate", now.toLocalDate());
        if (id != null) statement.param("id", id);
        else if (authorized != null) statement.param("authorized", authorized);
        var rows = statement.query((r, n) -> new Usage(r.getLong("id"), r.getString("name"), r.getBigDecimal("area_mu"),
                r.getObject("field_id") == null ? DEFAULT : new Profile(r.getBigDecimal("water_yuan_per_m3"),
                        r.getBigDecimal("fertilizer_yuan_per_kg_pure"), r.getBigDecimal("pesticide_yuan_per_mu"),
                        r.getBigDecimal("base_farming_yuan_per_mu"), r.getBigDecimal("target_yield_kg_per_mu"),
                        r.getBigDecimal("peanut_price_yuan_per_kg")), r.getBigDecimal("water"), r.getBigDecimal("pure"),
                r.getBigDecimal("spray_mu"), r.getBigDecimal("saving"), r.getBigDecimal("rain_saved"),
                r.getBoolean("simulated"),r.getBigDecimal("paid_water"),r.getBigDecimal("paid_fertilizer"),
                r.getBigDecimal("paid_spray"),r.getBigDecimal("paid_other"))).list();
        if (id != null && rows.isEmpty()) throw FieldService.fieldNotFound(id);
        return summarize(days, id == null ? null : rows.getFirst().profile(), rows);
    }

    public static BigDecimal defaultWaterYuanPerM3() {
        return DEFAULT.waterYuanPerM3();
    }

    Profile save(long id, Profile profile) {
        if (profile == null) throw invalidProfile();
        var values = new BigDecimal[]{profile.waterYuanPerM3(), profile.fertilizerYuanPerKgPure(),
                profile.pesticideYuanPerMu(), profile.baseFarmingYuanPerMu(),
                profile.targetYieldKgPerMu(), profile.peanutPriceYuanPerKg()};
        for (var value : values) {
            if (value == null || value.signum() < 0 || value.compareTo(MAX_PRICE) > 0
                    || value.stripTrailingZeros().scale() > 2) throw invalidProfile();
        }
        if (profile.targetYieldKgPerMu().signum() == 0) throw invalidProfile();
        int changed = jdbc.sql("""
                INSERT INTO field_economics_profile(field_id, water_yuan_per_m3, fertilizer_yuan_per_kg_pure,
                    pesticide_yuan_per_mu, base_farming_yuan_per_mu, target_yield_kg_per_mu, peanut_price_yuan_per_kg)
                SELECT id, :water, :fert, :spray, :base, :yield, :price FROM field WHERE id=:id
                ON CONFLICT(field_id) DO UPDATE SET water_yuan_per_m3=excluded.water_yuan_per_m3,
                    fertilizer_yuan_per_kg_pure=excluded.fertilizer_yuan_per_kg_pure,
                    pesticide_yuan_per_mu=excluded.pesticide_yuan_per_mu,
                    base_farming_yuan_per_mu=excluded.base_farming_yuan_per_mu,
                    target_yield_kg_per_mu=excluded.target_yield_kg_per_mu,
                    peanut_price_yuan_per_kg=excluded.peanut_price_yuan_per_kg, updated_at=now()
                """).params(Map.of("id", id, "water", values[0], "fert", values[1], "spray", values[2], "base", values[3],
                        "yield", values[4], "price", values[5])).update();
        if (changed == 0) throw FieldService.fieldNotFound(id);
        return new Profile(rounded(values[0]), rounded(values[1]), rounded(values[2]), rounded(values[3]),
                rounded(values[4]), rounded(values[5]));
    }

    private static ResponseStatusException invalidProfile() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "参数须为非负数且最多两位小数，目标亩产须大于零");
    }

    static Report summarize(int days, Profile profile, List<Usage> rows) {
        var fields = new ArrayList<FieldResult>();
        var total = new Totals(ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO);
        for (var row : rows) {
            var t = row.calculate();
            fields.add(new FieldResult(row.id(), row.name(), t, perMu(t), row.simulated()));
            total = new Totals(total.totalAreaMu().add(t.totalAreaMu()), total.totalWaterM3().add(t.totalWaterM3()),
                    total.waterCostYuan().add(t.waterCostYuan()), total.fertilizerCostYuan().add(t.fertilizerCostYuan()),
                    total.pesticideCostYuan().add(t.pesticideCostYuan()), total.baseFarmingCostYuan().add(t.baseFarmingCostYuan()),
                    total.totalInputYuan().add(t.totalInputYuan()), total.precisionSavingYuan().add(t.precisionSavingYuan()),
                    total.expectedRevenueYuan().add(t.expectedRevenueYuan()), total.rainSkipSavedWaterM3().add(t.rainSkipSavedWaterM3()));
        }
        var perMuTotal = perMu(total);
        var sharePcts = allocate(
                new BigDecimal[]{total.baseFarmingCostYuan().movePointRight(2), total.fertilizerCostYuan().movePointRight(2),
                        total.pesticideCostYuan().movePointRight(2), total.waterCostYuan().movePointRight(2)},
                total.totalInputYuan(), total.totalInputYuan().signum() > 0 ? new BigDecimal("100.00") : rounded(ZERO));
        var breakdown = List.of(
                new Cost("base", "基础农事", rounded(total.baseFarmingCostYuan()), perMuTotal.baseCostPerMu(), sharePcts[0]),
                new Cost("fertilizer", "肥料", rounded(total.fertilizerCostYuan()), perMuTotal.fertilizerCostPerMu(), sharePcts[1]),
                new Cost("pesticide", "植保", rounded(total.pesticideCostYuan()), perMuTotal.pesticideCostPerMu(), sharePcts[2]),
                new Cost("water", "水电", rounded(total.waterCostYuan()), perMuTotal.waterCostPerMu(), sharePcts[3]));
        return new Report(days, profile, DEFAULT, total, perMuTotal, breakdown, List.copyOf(fields),
                fields.stream().anyMatch(FieldResult::hasSimulatedData), NOTES);
    }

    private static PerMu perMu(Totals t) {
        var area = t.totalAreaMu();
        var totalPerMu = divide(t.totalInputYuan(), area);
        var parts = allocate(
                new BigDecimal[]{t.baseFarmingCostYuan(), t.fertilizerCostYuan(), t.pesticideCostYuan(), t.waterCostYuan()},
                area, totalPerMu);
        var net = t.expectedRevenueYuan().subtract(t.totalInputYuan());
        return new PerMu(totalPerMu, parts[0], parts[1], parts[2], parts[3],
                divide(t.precisionSavingYuan(), area), divide(t.expectedRevenueYuan(), area), divide(net, area),
                divide(net.subtract(t.precisionSavingYuan()), area));
    }

    private static BigDecimal[] allocate(BigDecimal[] amounts, BigDecimal divisor, BigDecimal target) {
        var result = new BigDecimal[amounts.length];
        if (divisor.signum() == 0) {
            for (int i = 0; i < amounts.length; i++) result[i] = rounded(ZERO);
            return result;
        }
        var errors = new BigDecimal[amounts.length];
        var sum = ZERO;
        for (int i = 0; i < amounts.length; i++) {
            if (amounts[i].signum() == 0) {
                result[i] = rounded(ZERO);
                errors[i] = null;
                continue;
            }
            var exact = amounts[i].divide(divisor, 10, RoundingMode.HALF_UP);
            result[i] = exact.setScale(2, RoundingMode.HALF_UP);
            errors[i] = exact.subtract(result[i]);
            sum = sum.add(result[i]);
        }
        int diffCents = target.subtract(sum).movePointRight(2).intValue();
        var cent = new BigDecimal("0.01");
        while (diffCents != 0) {
            int pick = -1;
            for (int i = 0; i < amounts.length; i++) {
                if (errors[i] == null) continue;
                if (diffCents < 0 && result[i].signum() <= 0) continue;
                if (pick == -1 || (diffCents > 0 ? errors[i].compareTo(errors[pick]) > 0 : errors[i].compareTo(errors[pick]) < 0)) {
                    pick = i;
                }
            }
            if (pick == -1) break;
            result[pick] = diffCents > 0 ? result[pick].add(cent) : result[pick].subtract(cent);
            errors[pick] = null;
            diffCents += diffCents > 0 ? -1 : 1;
        }
        return result;
    }

    private static BigDecimal divide(BigDecimal x, BigDecimal divisor) {
        return divisor.signum() == 0 ? rounded(ZERO) : x.divide(divisor, 2, RoundingMode.HALF_UP);
    }

    static BigDecimal rounded(BigDecimal x) { return x.setScale(2, RoundingMode.HALF_UP); }

    private static final String SQL = """
            SELECT f.id, f.name, f.area_mu, ep.*, coalesce(w.water,0) AS water,
                coalesce(w.pure,0)+coalesce(p.pure,0) AS pure,
                coalesce(p.spray_mu,0)+f.area_mu*manual.count AS spray_mu,
                coalesce(manual.paid_water,0) AS paid_water, coalesce(manual.paid_fertilizer,0) AS paid_fertilizer,
                coalesce(manual.paid_spray,0) AS paid_spray, coalesce(manual.paid_other,0) AS paid_other,
                coalesce(p.saving,0) AS saving, coalesce(rain.saved,0) AS rain_saved,
                coalesce(w.simulated,false) OR coalesce(p.simulated,false) OR coalesce(manual.simulated,false)
                    OR coalesce(rain.simulated,false) AS simulated
            FROM field f LEFT JOIN field_economics_profile ep ON ep.field_id=f.id
            CROSS JOIN LATERAL (
                SELECT sum(t.actual_water_m3) AS water, bool_or(t.is_simulated) AS simulated,
                    sum((SELECT sum(CASE
                         WHEN jsonb_typeof(t.actual_fertilizer->k)='number' THEN (t.actual_fertilizer->>k)::numeric
                         WHEN jsonb_typeof(t.actual_fertilizer->legacy)='number' THEN (t.actual_fertilizer->>legacy)::numeric
                         WHEN jsonb_typeof(t.fertilizer->k)='number' THEN (t.fertilizer->>k)::numeric
                         WHEN jsonb_typeof(t.fertilizer->legacy)='number' THEN (t.fertilizer->>legacy)::numeric ELSE 0 END)
                         FROM (VALUES ('nKg','n_kg'),('pKg','p_kg'),('kKg','k_kg'),('caKg','ca_kg')) nutrients(k,legacy)))
                         FILTER (WHERE t.mode='fertigation' AND NOT EXISTS (
                             SELECT 1 FROM prescription_map linked WHERE linked.id=t.prescription_id AND linked.field_id=f.id
                                 AND linked.map_type='fertilize' AND linked.status='executed')) AS pure
                FROM irrigation_task t WHERE t.field_id=f.id AND t.status='done'
                    AND coalesce(t.finished_at,t.created_at) BETWEEN :from AND :through
            ) w
            CROSS JOIN LATERAL (
                SELECT sum((SELECT sum(CASE WHEN jsonb_typeof(q.summary->k)='number' THEN (q.summary->>k)::numeric ELSE 0 END)
                    FROM unnest(ARRAY['total_n_kg','total_p2o5_kg','total_k2o_kg','total_cao_kg']) keys(k)))
                    FILTER (WHERE q.map_type='fertilize') AS pure,
                    sum(CASE WHEN jsonb_typeof(q.actual_summary->'coverageMu')='number' THEN (q.actual_summary->>'coverageMu')::numeric
                             WHEN jsonb_typeof(q.summary->'total_area_mu')='number' THEN (q.summary->>'total_area_mu')::numeric
                             ELSE f.area_mu END) FILTER (WHERE q.map_type='spray') AS spray_mu,
                    sum(CASE WHEN jsonb_typeof(q.summary->'estimated_saving_yuan')='number'
                             THEN (q.summary->>'estimated_saving_yuan')::numeric ELSE 0 END) AS saving,
                    bool_or(q.actual_summary->>'simulated'='true') AS simulated
                FROM prescription_map q WHERE q.field_id=f.id AND q.status='executed' AND q.map_type IN ('fertilize','spray')
                    AND coalesce(q.executed_at,q.confirmed_at,q.created_at) BETWEEN :from AND :through
            ) p
            CROSS JOIN LATERAL (
                SELECT count(*) FILTER (WHERE e.event_type='spray' AND e.unit IS DISTINCT FROM '元'
                           AND coalesce(e.remark,'') !~ '^【实付0([.]0+)?元】') AS count,
                    bool_or(e.remark LIKE '【模拟执行】%%') AS simulated,
                    sum(e.amount) FILTER (WHERE e.unit='元' AND e.event_type='irrigate') AS paid_water,
                    sum(e.amount) FILTER (WHERE e.unit='元' AND e.event_type IN ('fertilize','foliar_calcium')) AS paid_fertilizer,
                    sum(e.amount) FILTER (WHERE e.unit='元' AND e.event_type IN ('spray','growth_control')) AS paid_spray,
                    sum(e.amount) FILTER (WHERE e.unit='元' AND e.event_type NOT IN
                        ('irrigate','fertilize','foliar_calcium','spray','growth_control')) AS paid_other
                FROM farm_event e
                WHERE e.field_id=f.id AND (e.event_type='spray' OR e.unit='元') AND e.event_date BETWEEN :fromDate AND :throughDate
                    AND NOT EXISTS (SELECT 1 FROM prescription_map q WHERE q.farm_event_id=e.id AND q.field_id=f.id)
                    AND NOT EXISTS (SELECT 1 FROM irrigation_task t WHERE t.farm_event_id=e.id AND t.field_id=f.id)
            ) manual
            CROSS JOIN LATERAL (
                SELECT sum(CASE WHEN jsonb_typeof(l.payload->'savedWaterM3')='number'
                         THEN (l.payload->>'savedWaterM3')::numeric ELSE 0 END) AS saved,
                    bool_or(l.payload->>'simulated'='true' OR d.access_mode='simulated') AS simulated
                FROM irrigation_event_log l LEFT JOIN irrigation_device d ON d.id=l.device_id
                WHERE l.field_id=f.id AND l.event_type='rain_skip' AND l.created_at BETWEEN :from AND :through
            ) rain
            WHERE %s ORDER BY f.name, f.id
            """;
}
