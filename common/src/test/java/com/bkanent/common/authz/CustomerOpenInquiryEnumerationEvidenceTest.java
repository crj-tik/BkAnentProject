package com.bkanent.common.authz;

import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CustomerOpenInquiryEnumerationEvidenceTest {
    @Test
    void exactEmptyMayBeProvenButCannotBeReplayedAcrossCaseOrStaleWindow() throws Exception {
        var keys=KeyPairGenerator.getInstance("Ed25519");
        var market=keys.generateKeyPair();
        var customer=keys.generateKeyPair();
        var auth=keys.generateKeyPair();
        long at=Instant.parse("2026-12-15T10:00:00Z").getEpochSecond();
        var scope=new HandoffFinalizeCaseEvidence.Case(100,105,1,6,2,3,UUID.randomUUID(),1,1,1,
                "1".repeat(64),UUID.randomUUID(),at,at+15);
        var department=HandoffFinalizeCaseEvidence.issueDepartment(scope,"m",market.getPrivate());
        var store=new HandoffFinalizeCaseEvidence.FrozenStore(101,501,7,14,"2026-12-15");
        var permit=HandoffFinalizeCaseEvidence.issueCustomerReadPermit(department,store,UUID.randomUUID(),1,6,
                at,at+5,"a",auth.getPrivate());
        var request=HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryRequest(permit,"m",market.getPrivate());
        var proved=HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryProof(request,List.of(),"c",customer.getPrivate());
        assertTrue(HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryProof(department,permit,request,proved,
                "a",auth.getPublic(),"m",market.getPublic(),"c",customer.getPublic(),Instant.ofEpochSecond(at+1)).items().isEmpty());
        var different=HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryRequest(permit,"m",market.getPrivate());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->
                HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryProof(department,permit,different,proved,"a",auth.getPublic(),
                        "m",market.getPublic(),"c",customer.getPublic(),Instant.ofEpochSecond(at+1))).code());
        var item=new ListingDraftItemsEvidence.Item("3".repeat(64),"2".repeat(64));
        var altered=new HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof(proved.requestHash(),List.of(item),
                proved.keyId(),proved.signature());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->
                HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryProof(department,permit,request,altered,"a",auth.getPublic(),
                        "m",market.getPublic(),"c",customer.getPublic(),Instant.ofEpochSecond(at+1))).code());
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->
                HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryProof(department,permit,request,proved,"a",auth.getPublic(),
                        "m",market.getPublic(),"c",customer.getPublic(),Instant.ofEpochSecond(at+5))).code());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->
                HandoffFinalizeCaseEvidence.issueCustomerOpenInquiryProof(request,List.of(item,item),"c",customer.getPrivate())).code());
    }
}
