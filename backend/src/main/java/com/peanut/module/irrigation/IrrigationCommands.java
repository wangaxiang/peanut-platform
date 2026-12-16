package com.peanut.module.irrigation;

import static com.peanut.module.irrigation.IrrigationDeviceService.bad;
import static com.peanut.module.irrigation.IrrigationDeviceService.conflict;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class IrrigationCommands {
    public record Start(List<Integer> zones,int durationMin,String mode,BigDecimal waterAmountM3,
                        IrrigationProtocol.Fertilizer fertilizer,Long prescriptionId,boolean acknowledgeWarnings) {}
    public record Request(@Positive long fieldId,@Positive long deviceId,@NotEmpty @Size(max=16) List<@NotNull @Min(1) @Max(16) Integer> zoneIds,
                   @NotNull @Pattern(regexp="manual|scheduled") String triggerType,
                   @NotNull @Pattern(regexp="water_only|fertigation") String mode,@Min(5) @Max(240) int durationMin,
                   @DecimalMin("0.01") @Digits(integer=6,fraction=2) BigDecimal waterAmountM3,
                   IrrigationProtocol.Fertilizer fertilizer,@Positive Long prescriptionId,OffsetDateTime scheduledAt,
                   boolean acknowledgeWarnings,@Size(max=2000) String overrideBlockReason,@Size(max=4000) String remark) {}
    record Control(@NotNull @Pattern(regexp="open_valve|close_valve|emergency_stop") String action,
                   @Size(max=16) List<@NotNull @Min(1) @Max(16) Integer> zoneIds,
                   @Min(1) @Max(180) Integer durationMin,boolean acknowledgeWarnings,
                   @Size(max=2000) String overrideBlockReason) {}
    private record Plan(List<Integer> zones,int duration,String mode,BigDecimal water,IrrigationProtocol.Fertilizer fertilizer) {
        IrrigationAgronomyGuard.Task agronomy() { return new IrrigationAgronomyGuard.Task(mode,duration,water,fertilizer); }
    }

    private final IrrigationDeviceService devices;
    private final IrrigationAccess access;
    private final IrrigationAgronomyGuard guard;
    private final IrrigationMqtt mqtt;
    private final IrrigationTaskCatalog tasks;
    private final IrrigationPolicyService policies;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final TransactionTemplate transactions;

    IrrigationCommands(IrrigationDeviceService devices,IrrigationAccess access,IrrigationAgronomyGuard guard,IrrigationMqtt mqtt,
                       IrrigationTaskCatalog tasks,IrrigationPolicyService policies,JdbcClient jdbc,Clock clock,com.fasterxml.jackson.databind.ObjectMapper json,
                       PlatformTransactionManager transactionManager) {
        this.devices=devices; this.access=access; this.guard=guard; this.mqtt=mqtt; this.tasks=tasks; this.policies=policies;
        this.jdbc=jdbc; this.clock=clock; this.json=json;
        this.transactions=new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public long start(HttpServletRequest request,long deviceId,Start input) {
        var device=devices.find(deviceId,false);
        return create(request,new Request(device.fieldId(),deviceId,input.zones(),"manual",input.mode(),input.durationMin(),
                input.waterAmountM3(),input.fertilizer(),input.prescriptionId(),null,input.acknowledgeWarnings(),null,null)).id();
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public long createApproved(HttpServletRequest request,Request input,boolean rehearsal) {
        long id=prepare(request,input,rehearsal,true,false);
        dispatchAfterCommit(id,null,null);
        return id;
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public long createAutomatic(Request input,BigDecimal expectedFlow,Runnable safetyCheck) {
        if (!"manual".equals(input.triggerType()) || !"water_only".equals(input.mode()) || input.fertilizer()!=null
                || input.overrideBlockReason()!=null || input.acknowledgeWarnings()) throw bad("自治仅允许无警告的清水滴灌");
        java.util.Objects.requireNonNull(safetyCheck).run();
        long id=prepare(null,input,false,true,true);
        dispatchAfterCommit(id,expectedFlow,safetyCheck);
        return id;
    }

    private void dispatchAfterCommit(long id,BigDecimal expectedFlow,Runnable safetyCheck) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    sendStart(tasks.require(id),expectedFlow,safetyCheck);
                } catch (RuntimeException error) {
                    org.slf4j.LoggerFactory.getLogger(IrrigationCommands.class).warn("审批水肥任务 {} 派发未得到确认",id,error);
                }
            }
        });
    }

    IrrigationTaskCatalog.Task create(HttpServletRequest request,Request input) {
        long task=prepare(request,input,false,false,false);
        if (!"scheduled".equals(input.triggerType())) sendStart(tasks.require(task));
        return tasks.require(task);
    }

    private long prepare(HttpServletRequest request,Request input,boolean rehearsal,boolean approved,boolean automatic) {
        if (!automatic) access.check(request,input.fieldId(),true);
        boolean scheduled="scheduled".equals(input.triggerType());
        if (scheduled ? input.scheduledAt()==null || !input.scheduledAt().toInstant().isAfter(clock.instant()) : input.scheduledAt()!=null) {
            throw bad("定时任务须填写未来执行时间，立即任务无需填写");
        }
        var device=devices.find(input.deviceId(),false);
        sameField(device,input.fieldId());
        if (automatic && device.simulated()) throw conflict("自治派发须使用真实控制器");
        if (rehearsal && !device.simulated()) throw bad("演练方案只能使用模拟控制器");
        requireAvailable(device);
        ensureIdle(device);
        var plan=plan(device,input.zoneIds(),input.durationMin(),input.mode(),input.waterAmountM3(),input.fertilizer());
        var guards=guard.evaluateForDevice(input.fieldId(),plan.agronomy(),device.simulated());
        String override=!automatic && access.admin(request) && input.overrideBlockReason()!=null ? input.overrideBlockReason().strip() : "";
        checkGuards(guards,input.acknowledgeWarnings(),override);
        String actor=automatic?"agri-agent-autonomy":access.actor(request);
        java.util.function.LongSupplier reserveTask=()->{
            policies.get(input.fieldId(),true);
            var current=lock(input.deviceId());
            sameField(current,input.fieldId());
            if (automatic && current.simulated()) throw conflict("自治派发须使用真实控制器");
            if (rehearsal && !current.simulated()) throw bad("演练方案只能使用模拟控制器");
            requireAvailable(current);
            checkSerial(current);
            ensureIdle(current);
            if (device.zoneCount()!=current.zoneCount() || device.maxFlowLmin().compareTo(current.maxFlowLmin())!=0) {
                throw conflict("分区或参考流量已变化，请重新核对任务");
            }
            checkPrescription(input.prescriptionId(),current.fieldId());
            long id=reserve(current,plan,input.triggerType(),input.prescriptionId(),input.scheduledAt(),guards,actor,input.remark());
            devices.audit(current,id,"task_reviewed","审核水肥作业",actor,Map.of("acknowledgeWarnings",input.acknowledgeWarnings(),
                    "overrideBlockReason",override,"approvedBlocks",blocked(guards)));
            return id;
        };
        return approved ? reserveTask.getAsLong() : transactions.execute(tx->reserveTask.getAsLong());
    }

    void cancel(HttpServletRequest request,long id) {
        var first=tasks.require(id);
        access.check(request,first.fieldId(),true);
        String actor=access.actor(request);
        var error=transactions.execute(tx->{
            var device=lock(first.deviceId());
            var task=tasks.require(id);
            if ("cancelled".equals(task.status())) return null;
            if (!Set.of("pending","running","paused").contains(task.status())) throw conflict("该任务已结束");
            if ("pending".equals(task.status()) && !tasks.dispatched(id) && !startRecorded(id)) {
                finishPending(device,task,"cancelled","用户取消待执行任务","task_cancelled",actor,Map.of());
                return null;
            }
            sameField(device,task.fieldId());
            checkSerial(device);
            return publish(device,new IrrigationProtocol.Command(id,"stop",task.zoneIds(),task.durationMin(),task.mode(),null,null),actor);
        });
        if (error!=null) throw error;
    }

    void control(HttpServletRequest request,long deviceId,Control input) {
        if ("emergency_stop".equals(input.action())) {
            controlDevice(request,deviceId,"emergency_stop",true);
        } else {
            boolean opening="open_valve".equals(input.action());
            valves(request,deviceId,input.zoneIds(),opening,opening && input.durationMin()==null?15:input.durationMin(),
                    input.acknowledgeWarnings(),input.overrideBlockReason());
        }
    }

    public void control(HttpServletRequest request,long id,String action) {
        if (action==null || !Set.of("pause","stop","emergency_stop").contains(action)) throw bad("不支持该控制动作");
        controlDevice(request,id,action,false);
    }

    private void controlDevice(HttpServletRequest request,long id,String action,boolean requireOnline) {
        var error=transactions.execute(tx->{
            var device=lock(id);
            access.check(request,device.fieldId(),true);
            if (!"active".equals(device.status()) || requireOnline && !device.online()) throw conflict("控制器未启用或离线");
            checkSerial(device);
            var active=device.activeTask();
            if ("pause".equals(action) && (active==null || !"running".equals(active.path("status").asText()))) {
                throw conflict("当前没有可以暂停的作业");
            }
            return publish(device,new IrrigationProtocol.Command(active==null?null:active.path("id").asLong(),action,List.of(),null,
                    active==null?"water_only":active.path("mode").asText(),null,null),access.actor(request));
        });
        if (error!=null) throw error;
    }

    public void valve(HttpServletRequest request,long id,IrrigationProtocol.ValveChange change,Integer duration,boolean confirmed) {
        valves(request,id,List.of(change.id()),change.valve(),duration,confirmed,null);
    }

    private void valves(HttpServletRequest request,long id,List<Integer> zones,boolean open,Integer duration,boolean confirmed,String overrideBlockReason) {
        var original=devices.find(id,false);
        access.check(request,original.fieldId(),true);
        validateZones(original,zones);
        String override=access.admin(request) && overrideBlockReason!=null ? overrideBlockReason.strip() : "";
        List<IrrigationAgronomyGuard.Guardrail> guards=List.of();
        if (open) {
            if (duration==null || duration<1 || duration>180) throw bad("手动开阀时长须为 1–180 分钟");
            guards=guard.evaluateForDevice(original.fieldId(),new IrrigationAgronomyGuard.Task("water_only",duration,null,null),original.simulated());
            checkGuards(guards,confirmed,override);
        }
        var blockedCodes=blocked(guards);
        var error=transactions.execute(tx->{
            var device=lock(id);
            sameField(device,original.fieldId());
            validateZones(device,zones);
            if (!"active".equals(device.status()) || !device.online() || device.activeTask()!=null
                    || open && "fault".equals(device.currentPhase())) {
                throw conflict("当前状态无法手动控制分区阀门");
            }
            checkSerial(device);
            if (open && !override.isBlank() && !blockedCodes.isEmpty()) {
                devices.audit(device,null,"valve_override","管理员复核放行手动开阀",access.actor(request),
                        Map.of("zoneIds",zones,"overrideBlockReason",override,"approvedBlocks",blockedCodes));
            }
            return publish(device,new IrrigationProtocol.Command(null,"valve_control",zones,open?duration:null,"water_only",null,open),
                    access.actor(request));
        });
        if (error!=null) throw error;
    }

    void runScheduled(IrrigationTaskCatalog.Task candidate,IrrigationPolicyService.Policy observed,IrrigationContext.Observation observation) {
        boolean claimed=Boolean.TRUE.equals(transactions.execute(tx->{
            var policy=policies.get(candidate.fieldId(),true);
            if (!policy.equals(observed)) return false;
            var device=lock(candidate.deviceId());
            var task=tasks.require(candidate.id());
            if (!"pending".equals(task.status()) || tasks.dispatched(task.id())) return false;
            if (!policy.active() || device.fieldId()!=task.fieldId() || !available(device) || device.activeTask()!=null || device.valvesOpen()) {
                finishPending(device,task,"failed","到点时地块或控制器不可作业","task_failed","scheduler",Map.of()); return false;
            }
            Plan plan;
            try { plan=plan(device,task.zoneIds(),task.durationMin(),task.mode(),task.waterAmountM3(),task.fertilizer()); }
            catch (ResponseStatusException invalid) {
                finishPending(device,task,"failed",invalid.getReason(),"task_failed","scheduler",Map.of()); return false;
            }
            var guards=observation.guards(plan.agronomy());
            var rain=guards.stream().anyMatch(g->"rain_skip".equals(g.code()));
            if (policy.autoIrrigationRainSkip() && rain) {
                finishPending(device,task,"cancelled","定时任务因降水取消","rain_skip","scheduler",
                        Map.of("triggerType","scheduled","savedWaterM3",plan.water())); return false;
            }
            var approval=jdbc.sql("""
                    SELECT payload::text FROM irrigation_event_log WHERE task_id=:id AND event_type='task_reviewed'
                    ORDER BY id DESC LIMIT 1
                    """).param("id",task.id()).query(String.class).optional().map(this::parse).orElse(null);
            var approvedBlocks=new HashSet<String>();
            if (approval!=null) approval.path("approvedBlocks").forEach(x->approvedBlocks.add(x.asText()));
            boolean blocked=!approvedBlocks.containsAll(blocked(guards));
            boolean warned=guards.stream().anyMatch(g->"warn".equals(g.level()))
                    && (approval==null || !approval.path("acknowledgeWarnings").asBoolean());
            if (blocked || warned) {
                finishPending(device,task,"failed","到点复核发现未审核的农艺护栏","task_failed","scheduler",Map.of("guardrails",guards));
                return false;
            }
            jdbc.sql("UPDATE irrigation_task SET guardrails=CAST(:guards AS jsonb),fertilizer=CAST(:fertilizer AS jsonb) WHERE id=:id")
                    .param("guards",devices.encode(guards)).param("fertilizer",plan.fertilizer()==null?null:devices.encode(plan.fertilizer()))
                    .param("id",task.id()).update();
            devices.audit(device,task.id(),"task_dispatch_claimed","定时任务到点待下发","scheduler",Map.of());
            return true;
        }));
        if (claimed) sendStart(tasks.require(candidate.id()));
    }

    void runSensor(IrrigationPolicyService.Policy observed,IrrigationContext.Observation observation) {
        if ("scenario".equals(observation.moisture().source())) return;
        Long id=transactions.execute(tx->{
            var policy=policies.get(observed.fieldId(),true);
            if (!policy.equals(observed) || !policy.active() || !policy.autoIrrigationEnabled()) return null;
            var moisture=observation.moisture();
            if (moisture.relativeFcPct()==null || !"real".equals(moisture.source())
                    || !IrrigationContext.fresh(moisture.sampledAt(),clock.instant())) {
                sensorSkip(policy,"sensor_data_skip","缺少 30 分钟内有效实测墒情，已跳过补灌",Map.of()); return null;
            }
            if (BigDecimal.valueOf(moisture.relativeFcPct()).compareTo(policy.irrigationThresholdPct())>=0) return null;
            if (recent(policy.fieldId(),"sensor",false)) return null;
            if (policy.defaultIrrigationDeviceId()==null) {
                sensorSkip(policy,"sensor_device_skip","未配置默认水肥控制器",Map.of()); return null;
            }
            var device=lock(policy.defaultIrrigationDeviceId());
            if (device.fieldId()!=policy.fieldId() || !available(device) || device.activeTask()!=null || device.valvesOpen()) {
                sensorSkip(policy,"sensor_device_skip","默认控制器不可用于自动补灌",Map.of()); return null;
            }
            var plan=plan(device,java.util.stream.IntStream.rangeClosed(1,device.zoneCount()).boxed().toList(),
                    policy.defaultIrrigationDurationMin(),"water_only",null,null);
            var guards=observation.guards(plan.agronomy());
            if (guards.stream().anyMatch(g->"block".equals(g.level()) || "temperature_unavailable".equals(g.code()))) {
                sensorSkip(policy,"sensor_guard_skip","当前农艺条件不适合自动补灌",Map.of("guardrails",guards)); return null;
            }
            if (policy.autoIrrigationRainSkip() && guards.stream().anyMatch(g->"rain_skip".equals(g.code()))) {
                if (!recent(policy.fieldId(),"rain_skip",true)) devices.audit(device,null,"rain_skip","预报降水，自动补灌已避灌","sensor",
                        Map.of("triggerType","sensor","savedWaterM3",plan.water()));
                return null;
            }
            long task=reserve(device,plan,"sensor",null,null,guards,"sensor",null);
            devices.audit(device,task,"sensor_trigger","土壤墒情低于设定阈值，触发自动补灌","sensor",
                    Map.of("relativeFcPct",moisture.relativeFcPct(),"thresholdPct",policy.irrigationThresholdPct()));
            devices.notifyChange(devices.find(device.id(),false));
            return task;
        });
        if (id!=null) sendStart(tasks.require(id));
    }

    private void sensorSkip(IrrigationPolicyService.Policy policy,String type,String summary,Map<String,?> payload) {
        jdbc.sql("""
                INSERT INTO irrigation_event_log(field_id,event_type,summary,actor,payload)
                VALUES (:field,:type,:summary,'sensor',CAST(:payload AS jsonb))
                """).param("field",policy.fieldId()).param("type",type).param("summary",summary)
                .param("payload",devices.encode(payload)).update();
    }

    private boolean recent(long field,String kind,boolean event) {
        String query=event
                ? "SELECT EXISTS(SELECT 1 FROM irrigation_event_log WHERE field_id=:field AND event_type=:kind AND actor='sensor' AND created_at>=:cutoff)"
                : "SELECT EXISTS(SELECT 1 FROM irrigation_task WHERE field_id=:field AND trigger_type=:kind AND created_at>=:cutoff)";
        return jdbc.sql(query).param("field",field).param("kind",kind).param("cutoff",OffsetDateTime.now(clock).minusHours(24))
                .query(Boolean.class).single();
    }

    private void finishPending(IrrigationDeviceService.Device device,IrrigationTaskCatalog.Task task,String state,String reason,
                               String event,String actor,Map<String,?> payload) {
        jdbc.sql("""
                UPDATE irrigation_task SET status=:state,stage_phase=:state,finished_at=now(),failure_reason=:reason
                WHERE id=:id AND status='pending'
                """).param("state",state).param("reason","failed".equals(state)?reason:null).param("id",task.id()).update();
        if (device.fieldId()==task.fieldId()) devices.audit(device,task.id(),event,reason,actor,payload);
        else jdbc.sql("""
                INSERT INTO irrigation_event_log(field_id,device_id,task_id,event_type,summary,actor,payload)
                VALUES(:field,:device,:task,:type,:summary,:actor,CAST(:payload AS jsonb))
                """).param("field",task.fieldId()).param("device",device.id()).param("task",task.id()).param("type",event)
                .param("summary",reason).param("actor",actor).param("payload",devices.encode(payload)).update();
        devices.notifyChange(devices.find(device.id(),false));
    }

    private long reserve(IrrigationDeviceService.Device device,Plan plan,String trigger,Long prescription,OffsetDateTime scheduled,
                         List<IrrigationAgronomyGuard.Guardrail> guards,String actor,String remark) {
        String zoneArray="{"+String.join(",",plan.zones().stream().map(Object::toString).toList())+"}";
        long id=jdbc.sql("""
                INSERT INTO irrigation_task(field_id,device_id,zone_ids,trigger_type,water_amount_m3,fertilizer,
                    duration_min,mode,prescription_id,guardrails,operator,is_simulated,scheduled_at,remark)
                VALUES(:field,:device,CAST(:zones AS integer[]),:trigger,:water,CAST(:fertilizer AS jsonb),
                    :duration,:mode,:prescription,CAST(:guards AS jsonb),:actor,:simulated,:scheduled,:remark) RETURNING id
                """).param("field",device.fieldId()).param("device",device.id()).param("zones",zoneArray)
                .param("trigger",trigger).param("water",plan.water()).param("fertilizer",plan.fertilizer()==null?null:devices.encode(plan.fertilizer()))
                .param("duration",plan.duration()).param("mode",plan.mode()).param("prescription",prescription)
                .param("guards",devices.encode(guards)).param("actor",actor).param("simulated",device.simulated())
                .param("scheduled",scheduled).param("remark",remark).query(Long.class).single();
        devices.audit(device,id,"task_pending","创建水肥作业",actor,Map.of("simulated",device.simulated(),"triggerType",trigger));
        return id;
    }

    private void sendStart(IrrigationTaskCatalog.Task original) {
        sendStart(original,null,null);
    }

    private void sendStart(IrrigationTaskCatalog.Task original,BigDecimal expectedFlow,Runnable safetyCheck) {
        var error=transactions.execute(tx->{
            var device=lock(original.deviceId());
            var task=tasks.require(original.id());
            if (!"pending".equals(task.status()) || stopRequested(task.id()) || startRecorded(task.id())) return null;
            try {
                sameField(device,task.fieldId());
                requireAvailable(device);
                checkSerial(device);
                if (safetyCheck!=null) {
                    if (device.simulated()) throw conflict("自治派发须使用真实控制器");
                    if (expectedFlow.compareTo(device.maxFlowLmin())!=0)
                        throw conflict("控制器参考流量已变化，须重新核对自治放水上限");
                    safetyCheck.run();
                    checkGuards(guard.evaluateForDevice(task.fieldId(),new IrrigationAgronomyGuard.Task(task.mode(),
                            task.durationMin(),task.waterAmountM3(),task.fertilizer()),false),false,"");
                }
                if (device.activeTask()==null || device.activeTask().path("id").asLong()!=task.id() || device.valvesOpen()) {
                    throw conflict("设备已被其他作业占用");
                }
            } catch (ResponseStatusException refusal) {
                finishPending(device,task,"failed",refusal.getReason(),"command_rejected",task.operator(),Map.of());
                return refusal;
            }
            return publish(device,new IrrigationProtocol.Command(task.id(),"start",task.zoneIds(),task.durationMin(),
                    task.mode(),task.fertilizer(),null),task.operator());
        });
        if (error!=null) throw error;
    }

    private ResponseStatusException publish(IrrigationDeviceService.Device device,IrrigationProtocol.Command command,String actor) {
        ResponseStatusException unconfirmed=null;
        try { mqtt.publish(device,command); }
        catch (ResponseStatusException error) { unconfirmed=error; }
        devices.audit(device,command.taskId(),"command_"+command.action(),"提交水肥控制指令",actor,
                Map.of("acknowledged",unconfirmed==null,"simulated",device.simulated(),"zoneIds",command.zones()));
        return unconfirmed;
    }

    private boolean stopRequested(long task) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM irrigation_event_log WHERE task_id=:id
                             AND event_type IN ('command_stop','command_emergency_stop'))
                """).param("id",task).query(Boolean.class).single();
    }

    private boolean startRecorded(long task) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM irrigation_event_log WHERE task_id=:id AND event_type='command_start')")
                .param("id",task).query(Boolean.class).single();
    }

    private IrrigationDeviceService.Device lock(long id) {
        devices.find(id,true);
        return devices.find(id,false);
    }

    private void checkSerial(IrrigationDeviceService.Device device) {
        if (!device.simulated() && devices.serialInUseByPatrol(device.deviceSn())) throw conflict("设备序列号与巡田台账冲突");
    }

    private void checkPrescription(Long id,long field) {
        if (id!=null && !jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM prescription_map WHERE id=:id AND field_id=:field AND map_type='fertilize'
                                   AND status IN ('draft','confirmed','executed'))
                """).param("id",id).param("field",field).query(Boolean.class).single()) throw bad("来源必须是该地块可导入的施肥处方");
    }

    private static void checkGuards(List<IrrigationAgronomyGuard.Guardrail> guards,boolean acknowledged,String override) {
        if (!blocked(guards).isEmpty() && override.isBlank()) {
            throw conflict(guards.stream().filter(g->"block".equals(g.level())).findFirst().orElseThrow().message());
        }
        if (!acknowledged && guards.stream().anyMatch(g->"warn".equals(g.level()))) throw new WarningConfirmationRequired();
    }

    public static class WarningConfirmationRequired extends ResponseStatusException {
        WarningConfirmationRequired() { super(org.springframework.http.HttpStatus.BAD_REQUEST,"请确认已核对水肥作业安全提醒"); }
    }

    private static List<String> blocked(List<IrrigationAgronomyGuard.Guardrail> guards) {
        return guards.stream().filter(g->"block".equals(g.level())).map(IrrigationAgronomyGuard.Guardrail::code).toList();
    }

    private static void sameField(IrrigationDeviceService.Device device,long field) {
        if (device.fieldId()!=field) throw bad("控制器不属于当前地块");
    }

    private static boolean available(IrrigationDeviceService.Device device) {
        return "active".equals(device.status()) && device.online() && !"fault".equals(device.currentPhase());
    }

    private static void requireAvailable(IrrigationDeviceService.Device device) {
        if (!available(device)) throw conflict("控制器未在线或不可作业");
    }

    private static void ensureIdle(IrrigationDeviceService.Device device) {
        if (device.activeTask()!=null || device.valvesOpen()) throw conflict("请先结束设备当前操作");
    }

    private static void validateZones(IrrigationDeviceService.Device device,List<Integer> zones) {
        if (zones==null || zones.isEmpty() || zones.size()>device.zoneCount()
                || zones.stream().anyMatch(id->id==null || id<1 || id>device.zoneCount())
                || new HashSet<>(zones).size()!=zones.size()) throw bad("分区列表无效");
    }

    private static Plan plan(IrrigationDeviceService.Device device,List<Integer> zones,int duration,String mode,BigDecimal water,
                             IrrigationProtocol.Fertilizer fertilizer) {
        validateZones(device,zones);
        if (duration<5 || duration>240 || !Set.of("water_only","fertigation").contains(mode)) throw bad("作业方式或时长无效");
        BigDecimal estimated=device.maxFlowLmin().multiply(BigDecimal.valueOf((long)duration*zones.size()))
                .movePointLeft(3).setScale(2,RoundingMode.HALF_UP);
        if (water==null) water=estimated;
        if (water.signum()<=0 || water.compareTo(new BigDecimal("999999.99"))>0 || water.scale()>2) throw bad("预计用水量无效");
        if ("fertigation".equals(mode)) {
            if (fertilizer==null || Stream.of(fertilizer.nKg(),fertilizer.pKg(),fertilizer.kKg(),fertilizer.caKg(),fertilizer.concentrationPct())
                    .anyMatch(v->v!=null && (v.signum()<0 || v.scale()>6 || v.compareTo(new BigDecimal("999999.99"))>0))) throw bad("请填写有效的肥液参数");
            if (estimated.signum()<=0) throw bad("机具预计流量不足以安全兑肥");
            var computed=IrrigationContext.concentration(fertilizer,water.min(estimated));
            var concentration=fertilizer.concentrationPct()==null?computed:fertilizer.concentrationPct().max(computed);
            fertilizer=new IrrigationProtocol.Fertilizer(fertilizer.nKg(),fertilizer.pKg(),fertilizer.kKg(),fertilizer.caKg(),concentration);
        } else if (fertilizer!=null) throw bad("纯水灌溉不能填写肥液参数");
        return new Plan(zones,duration,mode,water,fertilizer);
    }

    private com.fasterxml.jackson.databind.JsonNode parse(String source) {
        try { return json.readTree(source); }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException(error); }
    }
}
