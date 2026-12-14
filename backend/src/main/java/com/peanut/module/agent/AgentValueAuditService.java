package com.peanut.module.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.peanut.module.auth.AuthHttp;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class AgentValueAuditService {
    private final JdbcClient db;
    private final AgentRepository repo;
    AgentValueAuditService(JdbcClient db,AgentRepository repo) { this.db=db; this.repo=repo; }

    JsonNode read(Long field,HttpServletRequest request) {
        var scope=AuthHttp.fields(request);
        if (field!=null) {
            AuthHttp.requireField(request,field,false);
            scope=List.of(field);
        }
        String filter=scope==null?"":scope.isEmpty()?" WHERE false":" WHERE id IN (:ids)";
        var query=db.sql("""
                WITH fields AS (SELECT id,name FROM field %s),
                audit AS (
                    SELECT a.*,f.name,reflection_json->>'decision' decision,
                        CASE WHEN action_type='IRRIGATION_TASK' AND status='EXECUTED'
                            AND jsonb_typeof(final_payload_json->'totalWaterM3')='number'
                        THEN coalesce(proposed_payload_json->>'baselineWaterM3',proposed_payload_json->>'totalWaterM3')::numeric END baseline
                    FROM agent_action_audit a JOIN fields f ON f.id=a.field_id
                ), recent AS (
                    SELECT id,field_id AS "fieldId",name AS "fieldName",scenario_key AS "scenarioKey",action_type AS "actionType",
                        safety_level AS "safetyLevel",status,decision,
                        coalesce(final_payload_json->>'title',final_payload_json->>'name',proposed_payload_json->>'title',
                            proposed_payload_json->>'name',CASE action_type WHEN 'IRRIGATION_TASK' THEN '水肥任务'
                            WHEN 'FARM_EVENT_BATCH' THEN '农事记录' WHEN 'VETOED_BLOCKED' THEN '农艺安全拦截' ELSE action_type END) title,
                        veto_reason AS "vetoReason",expected_gain_yuan_per_mu AS "expectedGainYuanPerMu",
                        reflection_json->>'reflectionSummary' AS "reflectionSummary",reflection_json->>'deepLink' AS "deepLink",
                        created_at AS "createdAt",executed_at AS "executedAt"
                    FROM audit ORDER BY created_at DESC,id DESC LIMIT 15
                )
                SELECT jsonb_build_object('scope','全部留存记录（含演练）','counts',jsonb_build_object(
                    'totalProposals',count(*),'executedCount',count(*) FILTER (WHERE status='EXECUTED'),
                    'approvedCount',count(*) FILTER (WHERE status='EXECUTED' AND decision='APPROVED'),
                    'modifiedApprovedCount',count(*) FILTER (WHERE status='EXECUTED' AND decision='MODIFIED_APPROVED'),
                    'rejectedCount',count(*) FILTER (WHERE status='REJECTED'),
                    'vetoBlockedCount',count(*) FILTER (WHERE status='VETOED_BLOCKED'),
                    'watchdogTriggeredCount',(SELECT count(*) FROM agent_watchdog_event WHERE field_id IN (SELECT id FROM fields)),
                    'activeMemoryCount',(SELECT count(*) FROM agent_field_memory WHERE field_id IN (SELECT id FROM fields)
                        AND active AND (expires_at IS NULL OR expires_at>now()))),
                    'impact',jsonb_build_object('cumulativeEstimatedSavedYuanPerMu',
                        coalesce(sum(expected_gain_yuan_per_mu) FILTER (WHERE status='EXECUTED'),0),
                        'estimatedWaterSavedPct',round(100*sum(baseline-(final_payload_json->>'totalWaterM3')::numeric)
                            FILTER (WHERE baseline>0)/nullif(sum(baseline) FILTER (WHERE baseline>0),0),2),
                        'waterBasis','仅比较已执行水肥单原定量与批准量，负值表示增量，无定量基线的拦截不计'),
                    'timeline',coalesce((SELECT jsonb_agg(recent ORDER BY "createdAt" DESC,id DESC) FROM recent),'[]'::jsonb))
                FROM audit
                """.formatted(filter));
        if (scope!=null && !scope.isEmpty()) query.param("ids",scope);
        return query.query((r,n)->repo.parse(r.getString(1))).single();
    }
}
