package com.peanut.module.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

class AgentExecutionValidationTest {
    private final ObjectMapper json=new ObjectMapper();
    private final JdbcClient db=mock(JdbcClient.class);
    private final AgentExecution execution=new AgentExecution(null,null,null,db,json,null,null,null,null,null,null);

    @Test
    void rejectsWaterThatRoundsToZero() throws Exception {
        rejects("{\"deviceId\":1,\"waterM3PerMu\":0.001,\"totalWaterM3\":0,\"zoneIds\":[1]}", "四舍五入");
    }

    @ParameterizedTest
    @ValueSource(strings={"null","[]","[null]","[1,null]","{}"})
    void rejectsInvalidZoneSelections(String zones) throws Exception {
        rejects("{\"deviceId\":1,\"waterM3PerMu\":1,\"totalWaterM3\":1,\"zoneIds\":"+zones+"}", "阀区");
    }

    @Test
    void alertTransitionIsFieldScopedAndLoggedOnlyOnce() {
        var update=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
        var history=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
        when(db.sql(contains("UPDATE iot_alert"))).thenReturn(update);
        when(db.sql(contains("INSERT INTO iot_alert_operation"))).thenReturn(history);
        when(update.update()).thenReturn(1,0);
        var action=json.createObjectNode().put("fieldId",7).put("actionType","ALERT_RESOLVE");
        var payload=json.createObjectNode().put("alertId",23).put("alertAction","resolve").put("note","现场已复核");
        var link=execution.execute(action,payload,"operator",null);
        assertThat(link.ids()).containsExactly(23L);
        assertThat(link.deepLink()).endsWith("fieldId=7");
        verify(update).param("field",7L);
        verify(update).param("id",23L);
        verify(history).param("actor","operator");
        verify(history).param("action","resolve");
        assertThatThrownBy(()->execution.execute(action,payload,"operator",null)).isInstanceOf(ResponseStatusException.class);
        verify(history,times(1)).update();
    }

    @Test
    void reviewRequiresPendingDetectionOnThisField() {
        var pests=mock(com.peanut.module.pest.PestWorkbench.class);
        var executor=new AgentExecution(null,null,null,db,json,null,null,null,null,null,pests);
        var query=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
        when(db.sql(contains("expert_status='unreviewed'"))).thenReturn(query);
        JdbcClient.MappedQuerySpec<Long> rows=mock(JdbcClient.MappedQuerySpec.class);
        when(query.query(Long.class)).thenReturn(rows);
        when(rows.optional()).thenReturn(java.util.Optional.empty(),java.util.Optional.of(23L));
        var action=json.createObjectNode().put("fieldId",7).put("actionType","PEST_REVIEW");
        var payload=json.createObjectNode().put("detectionId",23).put("reviewStatus","rejected").put("advice","误报");
        assertThatThrownBy(()->executor.execute(action,payload,"operator",null)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(pests);
        verify(query).param("field",7L);
        var link=executor.execute(action,payload,"operator",null);
        verify(pests).review(null,23,new com.peanut.module.pest.PestWorkbench.Review("rejected",null,"none","误报",null));
        assertThat(link.deepLink()).isEqualTo("#/pest?fieldId=7&detectionId=23");
    }
    private void rejects(String payload,String message) throws Exception {
        var action=json.createObjectNode().put("fieldId",7).put("actionType","IRRIGATION_TASK");
        action.putObject("proposedPayload").put("treatedAreaMu",1);
        var input=json.readTree(payload);
        assertThatThrownBy(()->execution.execute(action,input,"operator",null))
                .isInstanceOfSatisfying(ResponseStatusException.class,error->{
                    assertThat(error.getStatusCode().value()).isEqualTo(400);
                    assertThat(error.getReason()).contains(message);
                });
        verifyNoInteractions(db);
    }
}
