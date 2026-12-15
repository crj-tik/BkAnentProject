package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class CustomerHandoffInquiryCaseTest {
    @Test void rejectsListingTrustAndStaleOrOtherCustomerProof() throws Exception {
        var g=KeyPairGenerator.getInstance("Ed25519");
        var mk=g.generateKeyPair();
        var auth=g.generateKeyPair();
        var customer=g.generateKeyPair();
        var at=Instant.parse("2026-12-15T05:40:00Z");
        var clock=Clock.fixed(at,ZoneOffset.UTC);
        long now=at.getEpochSecond();
        var old=new HandoffFinalizeCaseEvidence.Case(50,71,103,104,105,106,UUID.randomUUID(),
                1,2,3,"a".repeat(64),UUID.randomUUID(),now,now+10);
        var department=HandoffFinalizeCaseEvidence.issueDepartment(old,"m",mk.getPrivate());
        var shop=new HandoffFinalizeCaseEvidence.FrozenStore(881,1881,1,33,"2026-12-15");
        var id=UUID.randomUUID();
        var listing=HandoffFinalizeCaseEvidence.issueReadPermit(department,shop,id,1,2,now,now+5,"a",auth.getPrivate());
        var customerRead=HandoffFinalizeCaseEvidence.issueCustomerReadPermit(department,shop,id,1,2,now,now+5,"a",auth.getPrivate());
        var r=new CustomerHandoffInquiryCase(new JdbcTemplate(new DriverManagerDataSource("jdbc:never-open:read-rejected")));
        assertThrows(AuthzException.class,()->r.inspectDeparted(department,listing,
                "m",mk.getPublic(),"a",auth.getPublic(),"c",customer.getPrivate(), x -> fail("不得探测真实数据库"),clock));
        assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyReadPermit(department,customerRead,"a",auth.getPublic(),at));
        var challenge=UUID.randomUUID();
        var ml=HandoffFinalizeCaseEvidence.attestCustomerMarketingCurrent(customerRead,challenge,at,"m",mk.getPrivate());
        var ac=HandoffFinalizeCaseEvidence.attestCustomerAuthCurrent(customerRead,challenge,at,"a",auth.getPrivate());
        HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(customerRead,challenge,ml,at,"m",mk.getPublic());
        HandoffFinalizeCaseEvidence.verifyCustomerLiveAuth(customerRead,challenge,ac,at,"a",auth.getPublic());
        assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyCustomerLiveAuth(customerRead,UUID.randomUUID(),ac,at,"a",auth.getPublic()));
        assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(customerRead,challenge,ml,at.plusSeconds(3),"m",mk.getPublic()));
        assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyLiveAuth(customerRead,challenge,ac,at,"a",auth.getPublic()));
        var digest=CustomerHandoffInquiryCase.archiveDigest(customerRead.nonce(),List.of("two","one"));
        assertEquals(digest,CustomerHandoffInquiryCase.archiveDigest(customerRead.nonce(),List.of("one","two")));
        assertNotEquals(digest,CustomerHandoffInquiryCase.archiveDigest(UUID.randomUUID(),List.of("one","two")));
        var proof=HandoffFinalizeCaseEvidence.issueCustomerInquiryProof(customerRead,digest,"c",customer.getPrivate());
        assertEquals(digest,HandoffFinalizeCaseEvidence.verifyCustomerInquiryProof(department,customerRead,proof,
                "a",auth.getPublic(),"c",customer.getPublic(),at));
        var differentRead=HandoffFinalizeCaseEvidence.issueCustomerReadPermit(department,shop,id,1,2,now,now+5,"a",auth.getPrivate());
        assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyCustomerInquiryProof(department,differentRead,proof,
                "a",auth.getPublic(),"c",customer.getPublic(),at));
    }

    @Test void opaqueItemReferenceStableWithinOriginalCutButNeverReusableAcrossVersionOrSignature() throws Exception {
        var generator=KeyPairGenerator.getInstance("Ed25519");
        var marketing=generator.generateKeyPair();
        var auth=generator.generateKeyPair();
        var customer=generator.generateKeyPair();
        long t=Instant.parse("2026-12-15T05:40:00Z").getEpochSecond();
        var id=UUID.randomUUID();
        var one=new HandoffFinalizeCaseEvidence.Case(50,70,123,125,126,127,id,2,3,5,"a".repeat(64),UUID.randomUUID(),t,t+10);
        var another=new HandoffFinalizeCaseEvidence.Case(50,70,123,125,126,127,id,2,3,5,"a".repeat(64),UUID.randomUUID(),t+1,t+11);
        var nextCut=new HandoffFinalizeCaseEvidence.Case(50,70,123,125,126,127,id,2,3,6,"b".repeat(64),UUID.randomUUID(),t+1,t+11);
        var d1=HandoffFinalizeCaseEvidence.issueDepartment(one,"m",marketing.getPrivate());
        var d2=HandoffFinalizeCaseEvidence.issueDepartment(another,"m",marketing.getPrivate());
        var d3=HandoffFinalizeCaseEvidence.issueDepartment(nextCut,"m",marketing.getPrivate());
        var stable=HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(d1,99,"c",customer.getPrivate());
        assertEquals(stable,HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(d2,99,"c",customer.getPrivate()));
        assertNotEquals(stable,HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(d3,99,"c",customer.getPrivate()));
        assertNotEquals(stable,HandoffFinalizeCaseEvidence.customerInquiryOpaqueRef(d1,100,"c",customer.getPrivate()));
        var loc=new HandoffFinalizeCaseEvidence.FrozenStore(1,2,3,4,"2026-12-15");
        var grant=UUID.randomUUID();
        var permit=HandoffFinalizeCaseEvidence.issueCustomerReadPermit(d1,loc,grant,3,7,t,t+5,"a",auth.getPrivate());
        var selected=new HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection(99,11,"5","OPEN","2026-12-15","e".repeat(64));
        var request=HandoffFinalizeCaseEvidence.issueCustomerInquiryItemRequest(permit,selected,"m",marketing.getPrivate());
        var wrong=HandoffFinalizeCaseEvidence.issueCustomerInquiryItemRequest(permit,
                new HandoffFinalizeCaseEvidence.CustomerInquiryItemSelection(99,11,"6","OPEN","2026-12-15","e".repeat(64)),
                "m",marketing.getPrivate());
        var proof=HandoffFinalizeCaseEvidence.issueCustomerInquiryItemProof(request,stable,"f".repeat(64),"c",customer.getPrivate());
        var now=Instant.ofEpochSecond(t+1);
        assertEquals(proof,HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemProof(d1,permit,request,proof,
                "a",auth.getPublic(),"m",marketing.getPublic(),"c",customer.getPublic(),now));
        assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemProof(d1,permit,wrong,proof,
                "a",auth.getPublic(),"m",marketing.getPublic(),"c",customer.getPublic(),now));
        var other=HandoffFinalizeCaseEvidence.issueCustomerReadPermit(d1,loc,grant,3,7,t+1,t+6,"a",auth.getPrivate());
        assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemProof(d1,other,request,proof,
                "a",auth.getPublic(),"m",marketing.getPublic(),"c",customer.getPublic(),now));
    }
}
