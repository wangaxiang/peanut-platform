package com.peanut.module.agent;

import com.peanut.module.field.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import static java.math.BigDecimal.*;

@Component
class FleetSchedulerEngine {
    record Item(int priority,long fieldId,String fieldName,BigDecimal areaMu,String growthStage,String status,
                String action,String actionLabel,BigDecimal allocatedBudgetYuan,BigDecimal allocatedPumpHours,
                BigDecimal rescuedYuan,BigDecimal roi,String reason) {}
    record FleetPlan(int scopeFieldCount,BigDecimal totalBudgetYuan,BigDecimal usedBudgetYuan,
                     BigDecimal maxPumpHours,BigDecimal usedPumpHours,BigDecimal totalRescuedYuan,
                     String summary,List<Item> items) {}
    record Result(FleetPlan plan,List<AgentProposals.Card> cards,AgentProposals.Spatial spatial) {}
    record Candidate(long field,String action,String label,BigDecimal coverage,BigDecimal cost,BigDecimal hours,
                     BigDecimal saved,String reason) {
        BigDecimal ratio(BigDecimal resource) { return saved.divide(resource,8,RoundingMode.HALF_UP); }
        boolean partial() { return coverage.compareTo(ONE)<0; }
    }
    record Assessment(FieldVO field,AgronomistAgent.Report agro,EconomistAgent.Option option,
                      FieldWeather.SprayWindow spray,String reason) {}
    private final JdbcClient db;
    private final FieldService fields;
    private final PeanutYieldService yields;
    private final ScoutAgent scout;
    private final AgronomistAgent agronomist;
    private final EconomistAgent economist;
    private final OperationsAgent operations;
    private final AgentProposals proposals;

    FleetSchedulerEngine(JdbcClient db,FieldService fields,PeanutYieldService yields,ScoutAgent scout,
                         AgronomistAgent agronomist,EconomistAgent economist,OperationsAgent operations,AgentProposals proposals) {
        this.db=db; this.fields=fields; this.yields=yields; this.scout=scout; this.agronomist=agronomist;
        this.economist=economist; this.operations=operations; this.proposals=proposals;
    }

    Result schedule(List<Long> scope,BigDecimal budget,BigDecimal pump,AgentStrategyMode mode,
                    boolean heavy,boolean demo,LocalDate today) {
        return schedule(scope,budget,pump,mode,heavy,demo,today,true);
    }

    Result schedule(List<Long> scope,BigDecimal budget,BigDecimal pump,AgentStrategyMode mode,
                    boolean heavy,boolean demo,LocalDate today,boolean allowActions) {
        var ids=scope==null ? db.sql("SELECT id FROM field ORDER BY id").query(Long.class).list()
                : scope.isEmpty()?List.<Long>of():db.sql("SELECT id FROM field WHERE id IN (:ids) ORDER BY id")
                .param("ids",scope).query(Long.class).list();
        var reports=new LinkedHashMap<Long,Assessment>();
        var choices=new ArrayList<Candidate>();
        for (long id:ids) {
            var field=fields.get(id);
            var base=yields.evaluate(id);
            var reading=scout.read(id,base).data();
            var agro=agronomist.read(field,null,heavy,heavy,reading,base);
            var area=field.areaMu();
            boolean usable=area!=null && area.signum()>0;
            var best=economist.compare(base,reading,agro,mode,null,true,usable).whatIf().recommended();
            String reason=!usable ? "缺少有效地块面积" : agro.safety().blocked() ? String.join("；",agro.safety().reasons())
                    : best.costYuanPerMu().signum()==0 ? best.condition() : "预算或泵时不足，暂缓作业";
            reports.put(id,new Assessment(field,agro,best,reading.sprayWindow(),reason));
            if (!usable || agro.safety().blocked() || best.costYuanPerMu().signum()==0) continue;
            boolean drip="IRRIGATION_AND_CALCIUM".equals(best.action());
            var device=drip ? proposals.device(field,demo) : Optional.<AgentProposals.Device>empty();
            var factor=drip ? proposals.waterScale(id) : ONE;
            // 专家半田方案已折算为全田亩均值，不再重复打折。
            for (var coverage:List.of(ONE,new BigDecimal("0.5"))) {
                if (coverage.compareTo(best.coverage())>0) continue;
                if (device.isPresent() && device.get().capacity(coverage).compareTo(AgentProposals.MIN_BATCH_WATER)<0) {
                    reports.put(id,new Assessment(field,agro,best,reading.sprayWindow(),AgentProposals.LOW_FLOW_MESSAGE));
                    continue;
                }
                var scale=area.multiply(coverage).divide(best.coverage());
                var cost=best.costYuanPerMu().multiply(scale).setScale(2,RoundingMode.CEILING);
                var saved=best.savedYuanPerMu().multiply(scale).setScale(2,RoundingMode.DOWN);
                var hours=ZERO;
                String note=best.condition();
                if (drip) {
                    var flow=device.map(d->d.hourly(coverage)).orElse(valueOf(25));
                    hours=area.multiply(coverage).multiply(valueOf(PeanutYieldEngine.DRIP_WATER_M3_PER_MU))
                            .multiply(factor)
                            .divide(flow,2,RoundingMode.CEILING);
                    if (device.isEmpty()) note+="；无可用控制器，按 25 m³/h 估算";
                }
                String label=coverage.compareTo(best.coverage())<0 ? "半田先行 · "+best.label() : best.label();
                choices.add(new Candidate(id,best.action(),label,coverage,cost,hours,saved,note));
            }
        }
        var plan=allocate(reports,choices,budget,pump);
        var cards=new ArrayList<AgentProposals.Card>();
        for (var item:plan.items()) {
            if (!allowActions || cards.size()==2) break;
            if (item.status().equals("DEFERRED")) continue;
            var a=reports.get(item.fieldId());
            boolean partial="PARTIAL".equals(item.status());
            var preview=operations.preview(a.field(),mode,item.action(),partial?new BigDecimal("0.5"):ONE,
                    item.reason(),operations.devices(item.fieldId()),a.spray());
            var actions=proposals.propose(a.field(),"全基地排班",a.agro(),preview,today,demo,mode);
            if (!actions.isEmpty()) {
                var card=actions.getFirst();
                if (partial) ((com.fasterxml.jackson.databind.node.ObjectNode)card.proposedPayload())
                        .put("coverage",new BigDecimal("0.5")).put("scopeLabel","半田先行，作业前核对区域");
                cards.add(card);
            }
        }
        var pins=plan.items().stream().map(i->new AgentProposals.Pin(i.fieldId(),i.fieldName(),i.priority(),i.status(),i.actionLabel())).toList();
        if (pins.isEmpty()) return new Result(plan,cards,new AgentProposals.Spatial(null,null,"暂无可排程地块",null,null,pins));
        var first=pins.getFirst();
        return new Result(plan,cards,new AgentProposals.Spatial(first.fieldId(),first.fieldName(),"全基地作业优先级",null,first.label(),pins));
    }

    private static boolean fits(BigDecimal cost,BigDecimal hours,BigDecimal budget,BigDecimal pump) {
        return (budget==null || cost.compareTo(budget)<=0) && (pump==null || hours.compareTo(pump)<=0);
    }

    static FleetPlan allocate(Map<Long,Assessment> reports,List<Candidate> choices,BigDecimal budget,BigDecimal pump) {
        boolean pumpOnly=pump!=null && budget==null;
        var density=Comparator.comparing((Candidate c)->pumpOnly && c.hours().signum()>0)
                .thenComparing(c->pumpOnly ? (c.hours().signum()==0 ? c.saved() : c.ratio(c.hours()))
                        : c.ratio(c.cost()),Comparator.reverseOrder())
                .thenComparing(Candidate::saved,Comparator.reverseOrder()).thenComparingLong(Candidate::field);
        var ranked=choices.stream().sorted(density).toList();
        var chosen=new LinkedHashMap<Long,Candidate>();
        BigDecimal used=ZERO,hours=ZERO,total=ZERO;
        for (var c:ranked) {
            if (chosen.containsKey(c.field()) || !fits(used.add(c.cost()),hours.add(c.hours()),budget,pump)) continue;
            chosen.put(c.field(),c);
            used=used.add(c.cost()); hours=hours.add(c.hours()); total=total.add(c.saved());
        }
        // 对未排入的方案尝试单项替换或把已排全田缩至半田，仅接受总止损严格增加的变化。
        var halves=new HashMap<Long,Candidate>();
        for (var c:ranked) if (c.partial()) halves.put(c.field(),c);
        for (var c:ranked) {
            var prior=chosen.get(c.field());
            if (prior!=null && prior.saved().compareTo(c.saved())>=0) continue;
            var cost=used.add(c.cost()).subtract(prior==null?ZERO:prior.cost());
            var time=hours.add(c.hours()).subtract(prior==null?ZERO:prior.hours());
            var gain=c.saved().subtract(prior==null?ZERO:prior.saved());
            Candidate remove=null,replace=null;
            if (!fits(cost,time,budget,pump)) {
                var least=gain;
                for (var old:chosen.values()) {
                    if (old==prior) continue;
                    var half=halves.get(old.field());
                    for (var alt:Arrays.asList(half,null)) {
                        if (alt==old) continue;
                        var lost=old.saved().subtract(alt==null?ZERO:alt.saved());
                        if (lost.compareTo(least)<0 && fits(cost.subtract(old.cost()).add(alt==null?ZERO:alt.cost()),
                                time.subtract(old.hours()).add(alt==null?ZERO:alt.hours()),budget,pump)) {
                            remove=old; replace=alt; least=lost;
                        }
                    }
                }
                if (remove==null) continue;
                chosen.remove(remove.field());
                cost=cost.subtract(remove.cost()); time=time.subtract(remove.hours()); gain=gain.subtract(remove.saved());
                if (replace!=null) {
                    chosen.put(replace.field(),replace);
                    cost=cost.add(replace.cost()); time=time.add(replace.hours()); gain=gain.add(replace.saved());
                }
            }
            chosen.put(c.field(),c);
            used=cost; hours=time; total=total.add(gain);
        }
        var items=new ArrayList<Item>();
        for (var c:chosen.values().stream().sorted(density).toList()) {
            var field=reports.get(c.field()).field();
            items.add(new Item(items.size()+1,c.field(),field.name(),field.areaMu(),field.currentGrowthStage(),
                    c.partial()?"PARTIAL":"SCHEDULED",c.action(),c.label(),c.cost(),c.hours(),c.saved(),
                    c.ratio(c.cost()).setScale(2,RoundingMode.HALF_UP),c.reason()));
        }
        for (var entry:reports.entrySet()) if (!chosen.containsKey(entry.getKey())) {
            var field=entry.getValue().field();
            items.add(new Item(items.size()+1,entry.getKey(),field.name(),field.areaMu(),field.currentGrowthStage(),
                    "DEFERRED","OBSERVE","暂缓观察",ZERO,ZERO,ZERO,null,entry.getValue().reason()));
        }
        var summary=(reports.size()==1?"当前基地登记 1 块田，新增更多地块后自动启用跨田抢险排序。":"按单位资源可挽回产值排序。")
                +"已安排 "+chosen.size()+" 块田，预计投入 "+used+" 元，泵时 "+hours+" 小时，7 日预计挽回 "+total+" 元。";
        return new FleetPlan(reports.size(),budget,used,pump,hours,total,summary,items);
    }
}
