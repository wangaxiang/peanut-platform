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
    private final AgentExecution execution=new AgentExecution(null,null,null,db,json,null,null,null,null,null);

    @Test
    void rejectsWaterThatRoundsToZero() throws Exception {
        rejects("{\"deviceId\":1,\"waterM3PerMu\":0.001,\"totalWaterM3\":0,\"zoneIds\":[1]}", "四舍五入");
    }

    @ParameterizedTest
    @ValueSource(strings={"null","[]","[null]","[1,null]","{}"})
    void rejectsInvalidZoneSelections(String zones) throws Exception {
        rejects("{\"deviceId\":1,\"waterM3PerMu\":1,\"totalWaterM3\":1,\"zoneIds\":"+zones+"}", "阀区");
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
