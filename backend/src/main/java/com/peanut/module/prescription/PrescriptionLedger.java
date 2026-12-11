package com.peanut.module.prescription;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.irrigation.IrrigationWaterLedger;
import java.util.ArrayList;
import java.util.Comparator;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class PrescriptionLedger {
    record Group(long fieldId,String fieldName,long executedCount,long executingCount,BigDecimal areaMu,
                 BigDecimal estimatedSavingYuan,long irrigationExecutedCount,BigDecimal totalWaterM3) {}
    record Kpis(long executedCount,BigDecimal areaMu,BigDecimal averageFertilizerSavingPct,
                BigDecimal averagePesticideSavingPct,BigDecimal estimatedSavingYuan,long pendingEfficacyReviewCount,
                long irrigationExecutedCount,BigDecimal totalWaterM3,long rainSkipCount,BigDecimal rainSkipSavedWaterM3) {}
    record Ledger(Kpis kpis,List<ObjectNode> timeline,List<Group> byField) {}

    private final JdbcClient jdbc;
    private final PrescriptionStore store;
    private final Clock clock;
    private final IrrigationWaterLedger irrigation;

    PrescriptionLedger(JdbcClient jdbc,PrescriptionStore store,Clock clock,IrrigationWaterLedger irrigation) {
        this.jdbc=jdbc;
        this.store=store;
        this.clock=clock;
        this.irrigation=irrigation;
    }

    Ledger read(List<Long> fields,String type,int days) {
        var params=new LinkedHashMap<String,Object>();
        boolean onlyWater="irrigation".equals(type);
        String where=PrescriptionStore.scope(fields,onlyWater?null:type,params);
        var now=clock.instant().atOffset(ZoneOffset.UTC);
        var cutoff=now.minusDays(days);
        var rows=onlyWater?List.<ObjectNode>of():jdbc.sql("""
                SELECT row_to_json(r)::text FROM (
                  SELECT p.id,p.field_id,f.name AS field_name,p.title,p.map_type,p.status,p.chemical_name,
                         p.execution_progress,p.confirmed_at,p.executed_at,p.created_at,p.summary,p.actual_summary,p.farm_event_id,
                         CASE WHEN e.id IS NOT NULL THEN to_jsonb(e) END AS farm_event,
                         CASE WHEN p.map_type='spray' AND p.status='executed' AND p.executed_at IS NOT NULL
                              THEN p.executed_at+interval '7 days' END AS efficacy_review_due_at,
                         CASE WHEN p.map_type='spray' AND p.status='executed' THEN
                            EXISTS (SELECT 1 FROM pest_detection d
                              WHERE d.field_id=p.field_id AND d.created_at>=p.executed_at+interval '6 days'
                                AND d.expert_status<>'rejected' AND d.handling_status<>'ignored'
                                AND nullif(btrim(d.image_url),'') IS NOT NULL
                                AND d.is_simulated=COALESCE(p.actual_summary->>'simulated'='true',false)
                                AND (p.target_pest_code IS NULL OR
                                  CASE p.target_pest_code
                                    WHEN 'leaf_spot' THEN '叶斑病' WHEN 'rust' THEN '锈病' WHEN 'stem_rot' THEN '茎腐病'
                                    WHEN 'southern_blight' THEN '白绢病' WHEN 'aphid' THEN '蚜虫'
                                    WHEN 'spider_mite' THEN '红蜘蛛' WHEN 'grub' THEN '蛴螬' WHEN 'bollworm' THEN '棉铃虫'
                                  END = d.expert_pest_name
                                  OR d.expert_pest_name IS NULL AND EXISTS (
                                    SELECT 1 FROM jsonb_array_elements(COALESCE(d.expert_boxes,
                                       CASE WHEN jsonb_typeof(d.detections)='array' THEN d.detections END,'[]')) b
                                    WHERE b->>'name' IN (p.target_pest_code,CASE p.target_pest_code
                                      WHEN 'leaf_spot' THEN '叶斑病' WHEN 'rust' THEN '锈病' WHEN 'stem_rot' THEN '茎腐病'
                                      WHEN 'southern_blight' THEN '白绢病' WHEN 'aphid' THEN '蚜虫'
                                      WHEN 'spider_mite' THEN '红蜘蛛' WHEN 'grub' THEN '蛴螬' WHEN 'bollworm' THEN '棉铃虫' END)))
                              LIMIT 1)
                         ELSE false END AS efficacy_reviewed
                  FROM prescription_map p JOIN field f ON f.id=p.field_id
                  LEFT JOIN farm_event e ON e.id=p.farm_event_id AND e.field_id=p.field_id
                  WHERE p.status IN ('executed','executing')
                    AND coalesce(p.executed_at,p.confirmed_at,p.created_at)>=:cutoff AND
                """+where+"""
                  ORDER BY coalesce(p.executed_at,p.confirmed_at,p.created_at) DESC,p.id DESC
                ) r
                """).param("cutoff",cutoff).params(params).query((rs,n)->store.camel(store.object(rs.getString(1)))).list();
        for (var row:rows) {
            if (row.get("farmEvent") instanceof ObjectNode event) row.set("farmEvent",store.camel(event));
            row.put("operationType",row.path("mapType").asText());
        }
        var prescriptions=summarize(rows,now);
        if (type!=null && !type.isBlank() && !onlyWater) return prescriptions;
        var water=irrigation.read(fields,cutoff);
        var merged=new ArrayList<>(rows);
        merged.addAll(water.timeline());
        merged.sort(Comparator.comparing(PrescriptionLedger::eventTime).reversed()
                .thenComparing(row->row.path("id").longValue(),Comparator.reverseOrder()));
        var k=prescriptions.kpis();
        var totals=water.totals();
        return new Ledger(new Kpis(k.executedCount(),k.areaMu(),k.averageFertilizerSavingPct(),k.averagePesticideSavingPct(),
                k.estimatedSavingYuan(),k.pendingEfficacyReviewCount(),totals.irrigationExecutedCount(),totals.totalWaterM3(),
                totals.rainSkipCount(),totals.rainSkipSavedWaterM3()),merged,mergeWaterGroups(prescriptions.byField(),water.timeline()));
    }

    static List<Group> mergeWaterGroups(List<Group> prescriptions,List<ObjectNode> irrigationRows) {
        var groups=new LinkedHashMap<Long,Group>();
        prescriptions.forEach(group->groups.put(group.fieldId(),group));
        for (var row:irrigationRows) {
            long id=row.path("fieldId").longValue();
            var group=groups.getOrDefault(id,emptyGroup(id,row.path("fieldName").asText()));
            groups.put(id,new Group(id,group.fieldName(),group.executedCount(),group.executingCount(),group.areaMu(),
                    group.estimatedSavingYuan(),group.irrigationExecutedCount()+1,
                    group.totalWaterM3().add(number(row.path("actualWaterM3")))));
        }
        return List.copyOf(groups.values());
    }

    private static Group emptyGroup(long id,String name) {
        return new Group(id,name,0,0,BigDecimal.ZERO,BigDecimal.ZERO,0,BigDecimal.ZERO);
    }

    private static java.time.Instant eventTime(ObjectNode row) {
        for (String key:List.of("executedAt","confirmedAt","createdAt")) {
            if (row.hasNonNull(key)) return OffsetDateTime.parse(row.get(key).asText()).toInstant();
        }
        return java.time.Instant.MIN;
    }

    static Ledger summarize(List<ObjectNode> rows,OffsetDateTime now) {
        long done=0,review=0,measuredFertilize=0,measuredSpray=0;
        BigDecimal area=BigDecimal.ZERO,saving=BigDecimal.ZERO,fertilize=BigDecimal.ZERO,spray=BigDecimal.ZERO;
        var groups=new LinkedHashMap<Long,Group>();
        for (var row:rows) {
            long id=row.path("fieldId").longValue();
            String field=row.path("fieldName").asText();
            var group=groups.getOrDefault(id,emptyGroup(id,field));
            if (!"executed".equals(row.path("status").asText())) {
                groups.put(id,new Group(id,field,group.executedCount(),group.executingCount()+1,
                        group.areaMu(),group.estimatedSavingYuan(),0,BigDecimal.ZERO));
                continue;
            }
            var summary=row.path("summary");
            var actual=row.path("actualSummary");
            var areaNode=actual.path("coverageMu").isNumber()?actual.path("coverageMu"):summary.path("total_area_mu");
            var mu=number(areaNode);
            var cost=number(summary.path("estimated_saving_yuan"));
            done++;
            area=area.add(mu);
            saving=saving.add(cost);
            groups.put(id,new Group(id,field,group.executedCount()+1,group.executingCount(),
                    group.areaMu().add(mu),group.estimatedSavingYuan().add(cost),0,BigDecimal.ZERO));
            if (summary.path("saving_pct").isNumber()) {
                if ("spray".equals(row.path("mapType").asText())) {
                    spray=spray.add(summary.get("saving_pct").decimalValue());
                    measuredSpray++;
                } else {
                    fertilize=fertilize.add(summary.get("saving_pct").decimalValue());
                    measuredFertilize++;
                }
            }
            if (row.hasNonNull("efficacyReviewDueAt") && !row.path("efficacyReviewed").asBoolean()) {
                var due=OffsetDateTime.parse(row.path("efficacyReviewDueAt").asText());
                if (!due.isAfter(now.plusDays(1))) {
                    review++;
                    row.put("efficacyReviewStatus",due.isAfter(now)?"due_soon":"due");
                    row.put("efficacyReviewMessage",due.isAfter(now)?"距施药将满7天，建议上传照片复查防效":
                            "距施药已满7天，建议上传照片复查防效");
                }
            }
        }
        return new Ledger(new Kpis(done,area,average(fertilize,measuredFertilize),average(spray,measuredSpray),saving,review,0,BigDecimal.ZERO,0,BigDecimal.ZERO),
                rows,List.copyOf(groups.values()));
    }

    private static BigDecimal number(JsonNode value) {
        return value.isNumber()?value.decimalValue():BigDecimal.ZERO;
    }

    private static BigDecimal average(BigDecimal total,long count) {
        return count==0?null:total.divide(BigDecimal.valueOf(count),2,RoundingMode.HALF_UP);
    }
}
