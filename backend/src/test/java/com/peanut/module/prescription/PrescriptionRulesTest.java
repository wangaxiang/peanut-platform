package com.peanut.module.prescription;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.peanut.module.auth.AuthHttp;
import com.peanut.module.auth.AuthService;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class PrescriptionRulesTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test
    void allowsLocalAdminButRejectsMissingJwtIdentity() {
        var auth=mock(AuthService.class);
        var access=new PrescriptionAccess(auth);
        var request=new MockHttpServletRequest();
        access.check(request,42,true);
        assertThat(access.scope(request,null)).isNull();
        assertThat(access.admin(request)).isTrue();
        assertThat(access.actor(request)).isEqualTo("local-admin");

        when(auth.enabled()).thenReturn(true);
        assertThat(access.admin(request)).isFalse();
        assertStatus(()->access.check(request,42,true),HttpStatus.UNAUTHORIZED);
        assertStatus(()->access.scope(request,null),HttpStatus.UNAUTHORIZED);
    }

    @Test
    void retainsJwtRoleAndFieldRestrictions() {
        var auth=mock(AuthService.class);
        when(auth.enabled()).thenReturn(true);
        var access=new PrescriptionAccess(auth);
        var request=new MockHttpServletRequest();
        String attribute=AuthHttp.class.getName()+".user";
        request.setAttribute(attribute,new AuthService.User(1,"viewer","VIEWER",List.of(42L)));
        access.check(request,42,false);
        assertStatus(()->access.check(request,42,true),HttpStatus.FORBIDDEN);
        assertStatus(()->access.check(request,43,false),HttpStatus.FORBIDDEN);

        request.setAttribute(attribute,new AuthService.User(2,"operator","OPERATOR",List.of(42L)));
        access.check(request,42,true);
        assertThat(access.actor(request)).isEqualTo("operator");
        assertThat(access.admin(request)).isFalse();
        assertStatus(()->access.check(request,43,true),HttpStatus.FORBIDDEN);

        request.setAttribute(attribute,new AuthService.User(3,"admin","ADMIN",List.of()));
        access.check(request,43,true);
        assertThat(access.admin(request)).isTrue();
    }

    private static void assertStatus(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,HttpStatus status) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                e->assertThat(e.getStatusCode()).isEqualTo(status));
    }

    @Test
    void warningsAndBlocksRequireTheCorrespondingAuthorization() {
        var rules=json.createArrayNode();
        rules.addObject().put("level","warn");
        rules.addObject().put("level","block");
        var acknowledged=new PrescriptionApi.Confirm("manual_record",null,true,"现场负责人复核");
        assertThatThrownBy(()->PrescriptionService.enforceGuards(rules,acknowledged,false))
                .isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThatThrownBy(()->PrescriptionService.enforceGuards(rules,
                new PrescriptionApi.Confirm("manual_record",null,true," "),true))
                .isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThatThrownBy(()->PrescriptionService.enforceGuards(rules,
                new PrescriptionApi.Confirm("manual_record",null,false,"现场负责人复核"),true))
                .isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(400));
        PrescriptionService.enforceGuards(rules,acknowledged,true);
    }

    @Test
    void computesKpisAndGroupsFromExecutedWorkAndActualCoverage() {
        var now=OffsetDateTime.parse("2026-12-10T10:00:00+08:00");
        var fertilizer=entry(1,"fertilize","executed",12,10,20);
        var spray=entry(1,"spray","executed",8,30,50);
        spray.putObject("actualSummary").put("coverageMu",6);
        spray.put("efficacyReviewDueAt",now.minusHours(2).toString());
        var soon=entry(2,"spray","executed",14,50,30);
        soon.put("efficacyReviewDueAt",now.plusHours(10).toString());
        var current=entry(2,"spray","executing",200,80,500);
        var result=PrescriptionLedger.summarize(List.of(fertilizer,spray,soon,current),now);
        assertThat(result.kpis().executedCount()).isEqualTo(3);
        assertThat(result.kpis().areaMu()).isEqualByComparingTo("32");
        assertThat(result.kpis().averageFertilizerSavingPct()).isEqualByComparingTo("10");
        assertThat(result.kpis().averagePesticideSavingPct()).isEqualByComparingTo("40");
        assertThat(result.kpis().estimatedSavingYuan()).isEqualByComparingTo("100");
        assertThat(result.kpis().pendingEfficacyReviewCount()).isEqualTo(2);
        assertThat(spray.path("efficacyReviewStatus").asText()).isEqualTo("due");
        assertThat(soon.path("efficacyReviewStatus").asText()).isEqualTo("due_soon");
        assertThat(result.byField().get(1).executingCount()).isEqualTo(1);
    }

    private ObjectNode entry(long field,String type,String status,int area,int pct,int cost) {
        var row=json.createObjectNode().put("fieldId",field).put("fieldName","田"+field).put("mapType",type).put("status",status);
        row.putObject("summary").put("total_area_mu",area).put("saving_pct",pct).put("estimated_saving_yuan",cost);
        return row;
    }
}
