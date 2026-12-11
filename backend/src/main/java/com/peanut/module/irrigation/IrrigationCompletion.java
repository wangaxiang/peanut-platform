package com.peanut.module.irrigation;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.module.field.Agronomy;
import com.peanut.module.field.FarmEventRequest;
import com.peanut.module.field.FarmEventService;
import com.peanut.module.field.FarmEventType;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class IrrigationCompletion {
    record Finished(long taskId) {}
    private static final Logger LOG=LoggerFactory.getLogger(IrrigationCompletion.class);
    private static final String WRITTEN="""
            EXISTS(SELECT 1 FROM irrigation_event_log e WHERE e.task_id=t.id AND e.event_type='farm_event_written')
            """;
    private final JdbcClient jdbc;
    private final IrrigationTaskCatalog tasks;
    private final FarmEventService events;
    private final IrrigationDeviceService devices;
    private final Clock clock;
    private final TransactionTemplate transactions;

    IrrigationCompletion(JdbcClient jdbc,IrrigationTaskCatalog tasks,FarmEventService events,IrrigationDeviceService devices,
                         Clock clock,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.tasks=tasks; this.events=events; this.devices=devices; this.clock=clock;
        transactions=new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener
    public void finish(Finished receipt) { attempt(receipt.taskId()); }

    @Scheduled(fixedDelay=60000,initialDelay=60000)
    public void retry() {
        jdbc.sql("SELECT t.id FROM irrigation_task t WHERE status='done' AND farm_event_id IS NULL AND NOT "+WRITTEN
                +" ORDER BY t.id LIMIT 100").query(Long.class).list().forEach(this::attempt);
    }

    private void attempt(long id) {
        try { write(id); }
        catch (RuntimeException error) { LOG.error("Could not write irrigation farm event for task {}",id,error); }
    }

    void write(long id) {
        transactions.executeWithoutResult(tx->{
            var field=tasks.require(id).fieldId();
            jdbc.sql("SELECT id FROM field WHERE id=:id FOR UPDATE").param("id",field).query(Long.class).single();
            var needsWrite=jdbc.sql("SELECT status='done' AND farm_event_id IS NULL AND NOT "+WRITTEN
                    +" FROM irrigation_task t WHERE id=:id FOR UPDATE OF t").param("id",id).query(Boolean.class).single();
            if (!needsWrite) return;
            var task=tasks.require(id);
            var day=task.finishedAt()==null?LocalDate.now(clock.withZone(Agronomy.ZONE))
                    :task.finishedAt().atZoneSameInstant(Agronomy.ZONE).toLocalDate();
            String operator=task.operator();
            if (operator!=null && operator.length()>50) operator=operator.substring(0,50);
            var event=events.create(field,new FarmEventRequest(FarmEventType.IRRIGATE,day,operator,task.actualWaterM3(),
                    task.actualWaterM3()==null?null:"m³",remark(task)));
            jdbc.sql("UPDATE irrigation_task SET farm_event_id=:event WHERE id=:id").param("event",event.getId()).param("id",id).update();
            jdbc.sql("""
                    INSERT INTO irrigation_event_log(field_id,device_id,task_id,event_type,summary,payload)
                    VALUES(:field,:device,:task,'farm_event_written','灌溉完工已写入农事记录',CAST(:payload AS jsonb))
                    """).param("field",field).param("device",task.deviceId()).param("task",id)
                    .param("payload",devices.encode(Map.of("farmEventId",event.getId(),"simulated",task.isSimulated()))).update();
        });
    }

    private static String remark(IrrigationTaskCatalog.Task task) {
        var text=new StringBuilder(task.isSimulated()?"【模拟执行】":"");
        text.append("水肥任务 #").append(task.id());
        if ("fertigation".equals(task.mode())) {
            var actual=task.actualFertilizer();
            if (actual!=null && actual.isObject() && !actual.isEmpty()) text.append("，肥料实绩 ").append(nutrients(actual));
            else if (task.fertilizer()!=null) {
                var f=task.fertilizer();
                text.append("，肥料计划 N/P₂O₅/K₂O/CaO ").append(kg(f.nKg())).append("/")
                        .append(kg(f.pKg())).append("/").append(kg(f.kKg())).append("/").append(kg(f.caKg())).append(" kg");
            } else text.append("，控制器未上报肥料用量");
        }
        if (task.prescriptionId()!=null) text.append("，关联处方 #").append(task.prescriptionId());
        if (task.actualWaterM3()==null) text.append("，控制器未上报实际用水量");
        if (task.remark()!=null && !task.remark().isBlank()) text.append("。").append(task.remark());
        return text.toString();
    }

    private static String nutrients(JsonNode data) {
        return "N/P₂O₅/K₂O/CaO "+String.join("/",java.util.stream.Stream.of("nKg","pKg","kKg","caKg")
                .map(data::path).map(value->value.isNumber()?kg(value.decimalValue()):"未上报").toList())+" kg";
    }

    static String kg(java.math.BigDecimal value) {
        return value==null?"未上报":value.setScale(2,java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
