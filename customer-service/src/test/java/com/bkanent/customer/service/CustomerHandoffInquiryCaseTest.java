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
}
