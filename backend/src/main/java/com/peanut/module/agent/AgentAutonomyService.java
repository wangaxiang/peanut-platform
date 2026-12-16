package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.field.Agronomy;
import com.peanut.module.field.DemoScenarioService;
import com.peanut.module.field.FieldService;
import com.peanut.module.field.FieldVO;
import com.peanut.module.field.FieldWeather;
import com.peanut.module.field.PeanutYieldService;
import jakarta.annotation.PreDestroy;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AgentAutonomyService {
    public enum Mode { ADVISORY, SEMI_AUTO, GUARDED_AUTO }
    public enum EventKind { PEST_DETECTION, IOT_ALERT, NDVI_READY }
    public record Signal(long fieldId, EventKind kind, long sourceId) {}
    public record Policy(Mode mode,boolean morningPatrolEnabled,boolean eventTriggerEnabled,
                         boolean autoReflectionEnabled,boolean eveningWrapEnabled,BigDecimal maxAutoWaterM3PerMu,
                         BigDecimal maxDailyAutoBudgetYuan,String morningPatrolTime,String eveningWrapTime,
                         int eventCooldownHours,boolean quietHoursEnabled,String quietHoursStart,String quietHoursEnd) {
        public Policy(Mode mode,boolean morningPatrolEnabled,boolean eventTriggerEnabled,
                      boolean autoReflectionEnabled,boolean eveningWrapEnabled,BigDecimal maxAutoWaterM3PerMu,
                      BigDecimal maxDailyAutoBudgetYuan) {
            this(mode,morningPatrolEnabled,eventTriggerEnabled,autoReflectionEnabled,eveningWrapEnabled,
                    maxAutoWaterM3PerMu,maxDailyAutoBudgetYuan,"06:30","20:30",2,false,"22:00","06:00");
        }
    }
    public record PolicyUpdate(Mode mode,Boolean morningPatrolEnabled,Boolean eventTriggerEnabled,
                               Boolean autoReflectionEnabled,Boolean eveningWrapEnabled,
                               @DecimalMin("0.05") @DecimalMax("1.00") @Digits(integer=1,fraction=2) BigDecimal maxAutoWaterM3PerMu,
                               @DecimalMin("50") @DecimalMax("50000") @Digits(integer=5,fraction=2) BigDecimal maxDailyAutoBudgetYuan,
                               @Pattern(regexp="^([01][0-9]|2[0-3]):[0-5][0-9]$") String morningPatrolTime,
                               @Pattern(regexp="^([01][0-9]|2[0-3]):[0-5][0-9]$") String eveningWrapTime,
                               @Min(1) @Max(24) Integer eventCooldownHours,
                               Boolean quietHoursEnabled,
                               @Pattern(regexp="^([01][0-9]|2[0-3]):[0-5][0-9]$") String quietHoursStart,
                               @Pattern(regexp="^([01][0-9]|2[0-3]):[0-5][0-9]$") String quietHoursEnd) {}
    public record DayResult(List<JsonNode> runs,List<JsonNode> pendingActions) {}
    public record Inbox(Policy policy,List<JsonNode> pendingActions,List<JsonNode> recentRuns,
                        Map<String,Object> summaryCounts,JsonNode tomorrowWindow) {}

    enum Phase { MORNING_PATROL, EVENT_RESPONSE, AUTO_REFLECTION, EVENING_WRAP }
    private record Assessment(FieldVO field,ScoutAgent.Reading reading,AgronomistAgent.Report agronomy,
                              EconomistAgent.WhatIf economics) {}
    private record Staged(long run,AgentProposals.Card card,BigDecimal estimatedCost,boolean attemptAuto) {}

    static final Policy DEFAULT_POLICY=new Policy(Mode.SEMI_AUTO,true,true,true,true,
            new BigDecimal("0.25"),new BigDecimal("500.00"));
    private static final Logger LOG=LoggerFactory.getLogger(AgentAutonomyService.class);
    private static final BigDecimal URGENT_LOSS=BigDecimal.valueOf(30);
    private final AgentAutonomyStore store;
    private final AgentRepository repo;
    private final ObjectMapper json;
    private final FieldService fields;
    private final PeanutYieldService yields;
    private final ScoutAgent scout;
    private final AgronomistAgent agronomist;
    private final EconomistAgent economics;
    private final OperationsAgent operations;
    private final AgentProposals proposals;
    private final AgentActionService actions;
    private final FieldMemoryService memories;
    private final DemoScenarioService scenarios;
    private final FieldWeather weather;
    private final AgentAutonomyNotifier notifier;
    private final TransactionTemplate tx;
    private final TransactionTemplate simulationTx;
    private final Clock clock;
    private final ThreadPoolExecutor events=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128),r->new Thread(r,"agent-autonomy-events"),
            (r,e)->LOG.warn("自治事件队列已满，本次事件未处理"));

    AgentAutonomyService(AgentAutonomyStore store,AgentRepository repo,ObjectMapper json,FieldService fields,
                         PeanutYieldService yields,ScoutAgent scout,AgronomistAgent agronomist,EconomistAgent economics,
                         OperationsAgent operations,AgentProposals proposals,AgentActionService actions,FieldMemoryService memories,
                         DemoScenarioService scenarios,FieldWeather weather,AgentAutonomyNotifier notifier,TransactionTemplate tx,Clock clock) {
        this.store=store; this.repo=repo; this.json=json; this.fields=fields; this.yields=yields; this.scout=scout;
        this.agronomist=agronomist; this.economics=economics; this.operations=operations; this.proposals=proposals;
        this.actions=actions; this.memories=memories; this.scenarios=scenarios; this.weather=weather; this.notifier=notifier;
        this.tx=tx; this.clock=clock.withZone(Agronomy.ZONE);
        this.simulationTx=new TransactionTemplate(tx.getTransactionManager());
        this.simulationTx.setTimeout(2);
    }

    @PreDestroy
    void stop() { events.shutdownNow(); }

    public Policy policy(long field) { return store.policy(field); }

    public Policy update(long field,PolicyUpdate change) {
        return tx.execute(status->{
            store.lock(field,false);
            fields.get(field);
            var before=policy(field);
            var updated=new Policy(or(change.mode(),before.mode()),or(change.morningPatrolEnabled(),before.morningPatrolEnabled()),
                    or(change.eventTriggerEnabled(),before.eventTriggerEnabled()),or(change.autoReflectionEnabled(),before.autoReflectionEnabled()),
                    or(change.eveningWrapEnabled(),before.eveningWrapEnabled()),or(change.maxAutoWaterM3PerMu(),before.maxAutoWaterM3PerMu()),
                    or(change.maxDailyAutoBudgetYuan(),before.maxDailyAutoBudgetYuan()),
                    or(change.morningPatrolTime(),before.morningPatrolTime()),or(change.eveningWrapTime(),before.eveningWrapTime()),
                    or(change.eventCooldownHours(),before.eventCooldownHours()),or(change.quietHoursEnabled(),before.quietHoursEnabled()),
                    or(change.quietHoursStart(),before.quietHoursStart()),or(change.quietHoursEnd(),before.quietHoursEnd()));
            store.save(field,updated);
            return updated;
        });
    }

    private static <T> T or(T value,T previous) { return value==null?previous:value; }

    public Inbox inbox(long field) {
        var parcel=fields.get(field);
        String scene=scenarios.status().code();
        var window=store.latestWindow(field,scene);
        if (window==null || window.isNull()) window=previewTomorrowWindow(parcel);
        return new Inbox(policy(field),store.pending(field,scene,null),store.recent(field,scene),
                store.counts(field,scene,startOfDay(LocalDate.now(clock))),window);
    }

    @Scheduled(cron="0 * * * * *",zone="Asia/Shanghai")
    public void scheduleTick() {
        var now=LocalTime.now(clock).truncatedTo(ChronoUnit.MINUTES);
        scenarios.live(()->{
            for (long field:store.fields(null)) {
                var policy=policy(field);
                if (inQuietHours(policy,now)) continue;
                if (policy.morningPatrolEnabled() && now.equals(parseTime(policy.morningPatrolTime())))
                    process(field,Phase.MORNING_PATROL,null);
                if (policy.eveningWrapEnabled() && now.equals(parseTime(policy.eveningWrapTime())))
                    process(field,Phase.EVENING_WRAP,null);
            }
            return null;
        });
    }

    public void morning() { scheduled(Phase.MORNING_PATROL); }

    @Scheduled(cron="0 15 */6 * * *",zone="Asia/Shanghai")
    public void reflection() { scheduled(Phase.AUTO_REFLECTION); }

    public void evening() { scheduled(Phase.EVENING_WRAP); }

    private void scheduled(Phase phase) {
        scenarios.live(()->{
            for (long field:store.fields(null)) process(field,phase,null);
            return null;
        });
    }

    @TransactionalEventListener(fallbackExecution=true)
    public void onSignal(Signal signal) {
        events.execute(()->scenarios.live(()->{
            process(signal.fieldId(),Phase.EVENT_RESPONSE,signal);
            return null;
        }));
    }

    private void process(long field,Phase phase,Signal signal) {
        try {
            var staged=tx.execute(status->{
                store.lock(field,false);
                var policy=policy(field);
                if (!enabled(policy,phase)) return null;
                var now=OffsetDateTime.now(clock);
                if (phase==Phase.EVENT_RESPONSE && inQuietHours(policy,now.toLocalTime())) return null;
                if (phase==Phase.EVENT_RESPONSE && store.hasRun(field,"live",phase.name(),now.minusHours(policy.eventCooldownHours()))) return null;
                if ((phase==Phase.MORNING_PATROL || phase==Phase.EVENING_WRAP)
                        && store.hasRun(field,"live",phase.name(),startOfDay(now.toLocalDate()))) return null;
                return run(field,policy,phase,signal,false);
            });
            if (staged==null) return;
            if (staged.attemptAuto()) attempt(field,staged);
            if (phase==Phase.MORNING_PATROL && staged.card()!=null) notifier.notifyMorning(store.run(staged.run()));
        } catch (RuntimeException failure) {
            LOG.warn("地块 {} 的自主值班 {} 未完成",field,phase,failure);
        }
    }

    public DayResult patrolNow(Long requested,List<Long> scope) {
        return scenarios.with(scenarios.snapshot(),()->{
            if (scenarios.active()) throw conflict("当前处于演练沙盘，请使用「演练一天托管」");
            long field=requested!=null ? requested : store.fields(scope).stream().findFirst()
                    .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"没有可巡检的地块"));
            record ManualOutcome(Staged patrol,Long reflectionRunId) {}
            var outcome=tx.execute(status->{
                if (!store.lock(field,true)) throw conflict("当前地块正在值班，请稍后再巡检");
                fields.get(field);
                var policy=policy(field);
                var metrics=json.createObjectNode().put("simulation",false).put("manual",true);
                var patrol=inspect(field,policy,Phase.MORNING_PATROL,null,false,LocalDate.now(clock),metrics);
                var reflection=policy.autoReflectionEnabled()?run(field,policy,Phase.AUTO_REFLECTION,null,false):null;
                return new ManualOutcome(patrol,reflection==null?null:reflection.run());
            });
            if (outcome.patrol().attemptAuto()) attempt(field,outcome.patrol());
            var all=new ArrayList<JsonNode>();
            all.add(store.run(outcome.patrol().run()));
            if (outcome.reflectionRunId()!=null) all.add(store.run(outcome.reflectionRunId()));
            var cards=outcome.patrol().card()==null?List.<Long>of():List.of(outcome.patrol().card().id());
            return new DayResult(all,store.pending(field,"live",cards));
        });
    }

    public DayResult simulate(Long requested,List<Long> scope) {
        return scenarios.with(scenarios.snapshot(),()->{
            if (!scenarios.active()) throw conflict("请先选择一个演练沙盘，再模拟完整值班日");
            long field=requested!=null ? requested : store.fields(scope).stream().findFirst()
                    .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"没有可演练的地块"));
            return simulationTx.execute(status->{
                if (!store.lock(field,true)) throw conflict("当前地块正在值班，请稍后再演练");
                fields.get(field);
                var policy=policy(field);
                var all=new ArrayList<JsonNode>();
                var cards=new ArrayList<Long>();
                for (var phase:Phase.values()) {
                    var step=run(field,policy,phase,null,true);
                    all.add(store.run(step.run()));
                    if (step.card()!=null) cards.add(step.card().id());
                }
                return new DayResult(all,store.pending(field,scenarios.status().code(),cards));
            });
        });
    }

    private static boolean enabled(Policy policy,Phase phase) {
        return switch(phase) {
            case MORNING_PATROL -> policy.morningPatrolEnabled();
            case EVENT_RESPONSE -> policy.eventTriggerEnabled();
            case AUTO_REFLECTION -> policy.autoReflectionEnabled();
            case EVENING_WRAP -> policy.eveningWrapEnabled();
        };
    }

    private Staged run(long field,Policy policy,Phase phase,Signal signal,boolean simulation) {
        var scene=scenarios.status();
        var metrics=json.createObjectNode().put("simulation",simulation);
        if (!enabled(policy,phase)) return log(field,policy,phase,"NO_ACTION","已跳过","该地块关闭了此值班环节",metrics,null,null,false);
        if (phase==Phase.AUTO_REFLECTION) {
            var reviewed=simulation?List.<JsonNode>of():memories.reviewInternal(field);
            if (reviewed.isEmpty() && !simulation) return null;
            metrics.set("reflections",json.valueToTree(reviewed));
            return log(field,policy,phase,reviewed.isEmpty()?"NO_ACTION":"COMPLETED","作业后复盘",
                    simulation?"演练仅展示复盘阶段，实测回执到齐后由真实值班处理": "更新了 "+reviewed.size()+" 条作业复盘",
                    metrics,null,null,false);
        }
        var today=scene.active()?scene.simulatedDate():LocalDate.now(clock);
        if (phase==Phase.EVENING_WRAP) return wrap(field,policy,today,simulation,metrics);
        return inspect(field,policy,phase,signal,simulation,today,metrics);
    }

    private Assessment assessment(long field) {
        var parcel=fields.get(field);
        var base=yields.evaluate(field);
        var reading=scout.read(field,base,!scenarios.active()).data();
        var agro=agronomist.read(parcel,null,false,true,reading,base);
        var money=economics.compare(base,reading,agro,AgentStrategyMode.BALANCED,null,true,
                parcel.areaMu()!=null && parcel.areaMu().signum()>0).whatIf();
        return new Assessment(parcel,reading,agro,money);
    }

    private Staged inspect(long field,Policy policy,Phase phase,Signal signal,boolean simulation,LocalDate today,ObjectNode metrics) {
        var a=assessment(field);
        var option=a.economics().recommended();
        var reading=a.reading();
        metrics.set("estimatedOption",json.valueToTree(option));
        metrics.put("priority",a.agronomy().radar().priorityAction().level());
        metrics.put("rainProbability48hPct",reading.rainProbability48hPct()).put("rain48hMm",reading.rain48hMm());
        if (signal!=null) metrics.put("eventKind",signal.kind().name()).put("eventSourceId",signal.sourceId());
        var veto=agronomicVeto(a.agronomy(),reading);
        if (veto!=null) return log(field,policy,phase,"VETOED","农学红线拦截",veto,metrics,null,null,false);

        boolean urgent="high".equals(a.agronomy().radar().priorityAction().level())
                || option.savedYuanPerMu().compareTo(URGENT_LOSS)>=0
                || a.economics().atRiskYuanPerMu().compareTo(URGENT_LOSS)>=0 || signal!=null;
        boolean manual=metrics.path("manual").asBoolean();
        String headline=manual?"即时田间巡检":(phase==Phase.MORNING_PATROL?"晨间自主巡检":"事件响应");
        if (!urgent) return log(field,policy,phase,"NO_ACTION",headline,
                manual?"刚完成田间巡检，当前农情平稳，暂无急迫风险"
                        :(phase==Phase.MORNING_PATROL?"晨间巡检平稳，暂无急迫风险":"暂无急迫风险或需起草的措施"),metrics,null,null,false);
        String summary=joinSentences(a.agronomy().radar().priorityAction().summary(),option.label(),option.condition());
        if (policy.mode()==Mode.ADVISORY) return log(field,policy,phase,"COMPLETED",headline,summary,metrics,null,null,false);

        var notes=memories.active(field);
        if (!notes.isEmpty()) metrics.set("activeMemories",json.valueToTree(notes));
        AgentProposals.Card card;
        if (signal!=null && signal.kind()==EventKind.PEST_DETECTION) {
            if (store.safetyInterval(field)) return log(field,policy,phase,"VETOED","安全间隔期拦截",
                    "存在尚未到期的用药安全间隔，先复核现场及产品标签",metrics,null,null,false);
            card=proposals.draft(a.field(),true);
        } else {
            var plan=operations.preview(a.field(),AgentStrategyMode.BALANCED,option,operations.devices(field),reading.sprayWindow())
                    .proposedActionPreview();
            var candidates=proposals.propose(a.field(),"自主值班",a.agronomy(),plan,today,simulation,AgentStrategyMode.BALANCED);
            card=candidates.isEmpty()?proposals.schedule(field,today,"INSPECT",
                    signal==null?"核实值班发现的田间风险":"现场复核 "+signal.kind().name()+" #"+signal.sourceId()):candidates.getFirst();
        }
        String scene=scenarios.status().code();
        var realDay=LocalDate.now(clock);
        if (store.hasAction(field,scene,card.actionType(),startOfDay(realDay),startOfDay(realDay.plusDays(1)))) {
            return log(field,policy,phase,"NO_ACTION",headline,summary+"。今天已有同类型审批单",metrics,null,null,false);
        }
        repo.insertAction(null,scene,card);
        BigDecimal cost=a.field().areaMu()==null?null:option.costYuanPerMu().multiply(a.field().areaMu()).setScale(2,RoundingMode.CEILING);
        boolean attempt=policy.mode()==Mode.GUARDED_AUTO && phase==Phase.MORNING_PATROL && !simulation
                && "IRRIGATION_TASK".equals(card.actionType());
        if (policy.mode()==Mode.GUARDED_AUTO && !attempt) summary+="。已转人工确认："+(simulation?"演练不下发设备指令":
                phase==Phase.EVENT_RESPONSE?"事件响应只起草待办":"该动作不在自治白名单");
        return log(field,policy,phase,"ACTION_STAGED",headline,summary,metrics,card,cost,attempt);
    }

    static String agronomicVeto(AgronomistAgent.Report report,ScoutAgent.Reading reading) {
        if (report.safety().blocked()) return String.join("；",report.safety().reasons());
        if ("high".equals(report.radar().aflatoxin().level())) return "黄曲霉高风险，禁止自动灌溉";
        if (reading.rainRisk()) return "未来 48 小时有明显降雨风险，暂停派发";
        return null;
    }

    private void attempt(long field,Staged staged) {
        var day=startOfDay(LocalDate.now(clock));
        try {
            var result=tx.execute(status->{
                store.lock(field,false);
                var reservedCost=checkAutomatic(field,staged,day);
                var approved=actions.approveAutomatic(staged.card().id(),field,()->{
                    if (!store.lock(field,true)) throw conflict("地块策略或预算正在更新");
                    if (checkAutomatic(field,staged,day).compareTo(reservedCost)>0)
                        throw conflict("当前费用超过已预留的自治预算");
                });
                store.annotate(staged.run(),"COMPLETED","已预留自治灌溉任务",
                        "待核对派发回执，预算暂按估算成本保留",json.createObjectNode().put("autoCostYuan",reservedCost));
                return approved;
            });
            long task=result.required("linkedEntityId").longValue();
            boolean acknowledged=store.startAcknowledged(task);
            tx.executeWithoutResult(status->{
                var details=json.createObjectNode().put("irrigationTaskId",task);
                var failure=acknowledged?null:store.restoreRejectedDispatch(staged.card().id(),task);
                if (failure!=null) {
                    store.annotate(staged.run(),"ACTION_STAGED","已转人工确认","派发熔断："+failure,details.putNull("autoCostYuan"));
                } else {
                    store.annotate(staged.run(),acknowledged?"AUTO_EXECUTED":"COMPLETED","受控自治灌溉",
                            acknowledged?"控制指令已确认提交，实际用水待回传":"未收到成功派发回执，请核对设备状态",details);
                }
            });
        } catch (ResponseStatusException rejected) {
            store.annotate(staged.run(),"ACTION_STAGED","已转人工确认","自治熔断："+rejected.getReason(),json.createObjectNode());
        }
    }

    private BigDecimal checkAutomatic(long field,Staged staged,OffsetDateTime day) {
        var policy=policy(field);
        if (policy.mode()!=Mode.GUARDED_AUTO || !policy.morningPatrolEnabled() || scenarios.active()
                || !startOfDay(LocalDate.now(clock)).equals(day)) throw conflict("托管模式、日期或场景已改变");
        var a=assessment(field);
        var reading=a.reading();
        var payload=staged.card().proposedPayload();
        var veto=agronomicVeto(a.agronomy(),reading);
        if (veto==null && a.agronomy().holdIrrigation()) veto=String.join("；",a.agronomy().safety().reasons());
        if (veto==null && store.safetyInterval(field)) veto="存在待复核的用药安全间隔";
        if (veto==null && !reading.dry(a.field().currentGrowthStage())) veto="未取得可信的缺墒实测";
        if (veto==null && !weather.hasCurrentRainOutlook(field)) veto="缺少新鲜完整的 48 小时降雨预报";
        if (veto==null && store.unacknowledgedWarning(field)) veto="存在未确认的地块设备告警";
        var dispatchWater=dispatchWater(payload);
        var estimatedCost=staged.estimatedCost();
        if (estimatedCost!=null && dispatchWater!=null)
            estimatedCost=estimatedCost.max(store.estimatedWaterCost(field,dispatchWater));
        String reason=gate(policy,payload,estimatedCost,store.charged(field,staged.run(),day),
                reading.rainProbability48hPct(),reading.rain48hMm(),veto,
                payload.path("deviceId").canConvertToLong() && store.online(field,payload.path("deviceId").longValue()));
        if (reason!=null) throw conflict(reason);
        return estimatedCost;
    }

    static String gate(Policy policy,JsonNode payload,BigDecimal cost,BigDecimal spent,
                       Double probability,Double rainMm,String veto,boolean online) {
        if (veto!=null) return veto;
        if (!"water_only".equals(payload.path("mode").asText()) || payload.hasNonNull("fertilizer"))
            return "白名单仅允许清水滴灌";
        if (probability==null || !Double.isFinite(probability) || probability<0 || probability>=20
                || rainMm==null || !Double.isFinite(rainMm) || rainMm<0 || rainMm>=10) return "降雨预报未达到自治要求";
        var quota=payload.path("waterM3PerMu");
        var water=payload.path("totalWaterM3");
        var area=payload.path("treatedAreaMu");
        var dispatchWater=dispatchWater(payload);
        if (!quota.isNumber() || !water.isNumber() || !area.isNumber() || quota.decimalValue().signum()<=0
                || water.decimalValue().signum()<=0 || area.decimalValue().signum()<=0
                || quota.decimalValue().compareTo(policy.maxAutoWaterM3PerMu())>0
                || water.decimalValue().compareTo(policy.maxAutoWaterM3PerMu().multiply(area.decimalValue()))>0
                || dispatchWater==null || dispatchWater.compareTo(policy.maxAutoWaterM3PerMu().multiply(area.decimalValue()))>0)
            return "单次亩灌水定额超过自治上限或缺少可核对的设备放水上限";
        if (cost==null || cost.signum()<=0 || spent.add(cost).compareTo(policy.maxDailyAutoBudgetYuan())>0)
            return "预计费用不可核对或超过当日自治预算";
        if (!online) return "没有可用的在线真实控制器";
        if (payload.path("acknowledgeWarnings").asBoolean() || payload.path("requiresAcknowledgement").asBoolean())
            return "须逐条核对安全提醒";
        return null;
    }

    private static BigDecimal dispatchWater(JsonNode payload) {
        var flow=payload.path("maxFlowLMin");
        var duration=payload.path("durationMin");
        var zones=payload.path("zoneIds");
        if (!flow.isNumber() || flow.decimalValue().signum()<=0 || !duration.isIntegralNumber()
                || !duration.canConvertToInt() || duration.intValue()<5 || duration.intValue()>240
                || !zones.isArray() || zones.isEmpty()) return null;
        return flow.decimalValue().multiply(BigDecimal.valueOf((long)duration.intValue()*zones.size())).movePointLeft(3);
    }

    private Staged wrap(long field,Policy policy,LocalDate day,boolean simulation,ObjectNode metrics) {
        var parcel=fields.get(field);
        var forecast=weather.daily(field,parcel.currentGrowthStage(),null).days().stream()
                .filter(item->day.plusDays(1).equals(item.date())).findFirst().orElse(null);
        var window=tomorrowWindow(day.plusDays(1),forecast);
        metrics.set("tomorrowWindow",window);
        if (!simulation) metrics.set("today",store.totals(field,day,startOfDay(day),startOfDay(day.plusDays(1))));
        return log(field,policy,Phase.EVENING_WRAP,"COMPLETED","晚间结账与明日作业窗",
                (simulation?"演练不汇入真实台账。":"已按今日完工记录汇总，缺少实测用水时保留空值。")
                +window.required("advice").asText(),metrics,null,null,false);
    }

    private JsonNode previewTomorrowWindow(FieldVO parcel) {
        var scene=scenarios.status();
        var today=scene.active() && scene.simulatedDate()!=null ? scene.simulatedDate() : LocalDate.now(clock);
        var daily=weather.daily(parcel.id(),parcel.currentGrowthStage(),null);
        var forecast=daily==null || daily.days()==null ? null : daily.days().stream()
                .filter(item->today.plusDays(1).equals(item.date())).findFirst().orElse(null);
        return tomorrowWindow(today.plusDays(1),forecast);
    }

    private ObjectNode tomorrowWindow(LocalDate tomorrow,FieldWeather.Day forecast) {
        var result=json.createObjectNode().put("date",tomorrow.toString());
        if (forecast==null || !known(forecast.maxWindKmh()) || !known(forecast.precipitationMm())
                || !known(forecast.precipitationProbabilityPct()) || forecast.precipitationProbabilityPct()>100)
            return result.put("status","UNKNOWN").put("advice","缺少完整风雨预报，明早先复核再安排作业");
        boolean suitable=forecast.maxWindKmh()<12 && forecast.precipitationMm()<1 && forecast.precipitationProbabilityPct()<20;
        return result.put("status",suitable?"POTENTIAL":"DEFER").put("windMaxKmh",forecast.maxWindKmh())
                .put("rainMm",forecast.precipitationMm()).put("rainProbabilityPct",forecast.precipitationProbabilityPct())
                .put("advice",suitable?"明日预报低风少雨，明早复核实时风雨后可考虑适飞适药窗口":"明日有风雨风险，建议避开并改期");
    }

    private static boolean known(Double value) { return value!=null && Double.isFinite(value) && value>=0; }

    private Staged log(long field,Policy policy,Phase phase,String status,String headline,String summary,ObjectNode metrics,
                       AgentProposals.Card card,BigDecimal cost,boolean attempt) {
        long id=store.record(field,scenarios.status().code(),policy.mode(),phase.name(),status,headline,summary,metrics,card==null?null:card.id());
        return new Staged(id,card,cost,attempt);
    }

    private static String joinSentences(String... parts) {
        var out=new StringBuilder();
        for (String part:parts) {
            if (part==null) continue;
            String trimmed=part.trim().replaceAll("^[。；;]+|[。；;]+$","");
            if (trimmed.isEmpty()) continue;
            if (!out.isEmpty()) out.append('。');
            out.append(trimmed);
        }
        return out.toString();
    }

    static boolean inQuietHours(Policy policy,LocalTime time) {
        if (!policy.quietHoursEnabled()) return false;
        var start=parseTime(policy.quietHoursStart());
        var end=parseTime(policy.quietHoursEnd());
        if (start.equals(end)) return false;
        return start.isBefore(end) ? (!time.isBefore(start) && time.isBefore(end))
                : (!time.isBefore(start) || time.isBefore(end));
    }

    private static LocalTime parseTime(String hhmm) {
        return LocalTime.parse(hhmm).truncatedTo(ChronoUnit.MINUTES);
    }

    private static OffsetDateTime startOfDay(LocalDate day) { return day.atStartOfDay(Agronomy.ZONE).toOffsetDateTime(); }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT,reason); }
}
