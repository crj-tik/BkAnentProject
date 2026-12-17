package com.bkanent.common.authz;

import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MarketingHandoffFirstViewTest {
    @Test void firstViewProofNeverAcceptsFinalizeCaseOrAnotherAdministratorCommand() throws Exception {
        var gen=KeyPairGenerator.getInstance("Ed25519");
        var marketing=gen.generateKeyPair(); var auth=gen.generateKeyPair(); var customer=gen.generateKeyPair();
        var trust=new MarketingHandoffFirstView.Trust(new MarketingHandoffFirstView.Key("m-first",marketing.getPublic()),
                new MarketingHandoffFirstView.Key("a-first",auth.getPublic()),new MarketingHandoffFirstView.Key("c-first",customer.getPublic()));
        Instant now=Instant.parse("2026-12-17T02:00:00Z"); long sec=now.getEpochSecond();
        var scope=new MarketingHandoffFirstView.Scope(UUID.randomUUID(),UUID.randomUUID(),50,101,102,104,105,881,1881,55,3,701,
                1,2,3,"a".repeat(64),"b".repeat(64));
        var request=MarketingHandoffFirstView.offer(scope,"c".repeat(64),now,sec+10,trust.marketing().id(),marketing.getPrivate());
        var permit=MarketingHandoffFirstView.permit(request,trust.marketing(),now,sec+10,trust.auth().id(),auth.getPrivate());
        assertEquals(scope,MarketingHandoffFirstView.verify(request,permit,trust,now));
        var otherCommand=MarketingHandoffFirstView.offer(scope,"d".repeat(64),now,sec+10,trust.marketing().id(),marketing.getPrivate());
        assertThrows(AuthzException.class,()->MarketingHandoffFirstView.verify(otherCommand,permit,trust,now));
        var wrongStore=new MarketingHandoffFirstView.Scope(scope.caseRef(),scope.authEvent(),50,101,102,104,105,882,1882,56,3,701,
                1,2,3,scope.anchorHash(),scope.archiveHash());
        var changed=new MarketingHandoffFirstView.Offer(wrongStore,request.adminIngressHash(),request.challenge(),request.issued(),
                request.expires(),request.keyId(),request.signature());
        assertThrows(AuthzException.class,()->MarketingHandoffFirstView.verify(changed,permit,trust,now));
        var review=new HandoffFinalizeCaseEvidence.Case(50,701,101,102,103,104,UUID.randomUUID(),1,2,3,
                scope.archiveHash(),UUID.randomUUID(),sec,sec+10);
        var department=HandoffFinalizeCaseEvidence.issueDepartment(review,trust.marketing().id(),marketing.getPrivate());
        var legacy=HandoffFinalizeCaseEvidence.issueMovedCustomerAssetReadPermit(department,
                new HandoffFinalizeCaseEvidence.FrozenStore(881,55,3,1881,"2026-12-17"),UUID.randomUUID(),1,2,sec,sec+5,trust.auth().id(),auth.getPrivate());
        var wrongPurpose=new MarketingHandoffFirstView.Permit(permit.offerHash(),permit.challenge(),permit.issued(),permit.expires(),
                permit.keyId(),legacy.signature());
        assertThrows(AuthzException.class,()->MarketingHandoffFirstView.verify(request,wrongPurpose,trust,now));
        UUID challenge=UUID.randomUUID();
        var live=new MarketingHandoffFirstView.LivePair(MarketingHandoffFirstView.attestMarketing(permit,challenge,now,trust.marketing().id(),marketing.getPrivate()),
                MarketingHandoffFirstView.attestAuth(permit,challenge,now,trust.auth().id(),auth.getPrivate()));
        MarketingHandoffFirstView.verifyLive(permit,challenge,live,trust,now);
        assertThrows(AuthzException.class,()->MarketingHandoffFirstView.verifyLive(permit,UUID.randomUUID(),live,trust,now));
        assertThrows(AuthzException.class,()->MarketingHandoffFirstView.verifyLive(permit,challenge,
                new MarketingHandoffFirstView.LivePair(live.auth(),live.marketing()),trust,now));
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->MarketingHandoffFirstView.verify(request,permit,trust,now.plusSeconds(5))).code());
        var opaque=MarketingHandoffFirstView.opaque(scope,71,trust.customer().id(),customer.getPrivate());
        assertEquals(opaque,MarketingHandoffFirstView.opaque(scope,71,trust.customer().id(),customer.getPrivate()));
        assertNotEquals(opaque,MarketingHandoffFirstView.opaque(wrongStore,71,trust.customer().id(),customer.getPrivate()));
        var proof=MarketingHandoffFirstView.prove(request,permit,List.of(new ListingDraftItemsEvidence.Item(opaque,"e".repeat(64))),trust,now,customer.getPrivate());
        assertEquals(proof,MarketingHandoffFirstView.verifyProof(request,permit,proof,trust,now));
        var otherPermit=MarketingHandoffFirstView.permit(request,trust.marketing(),now,sec+10,trust.auth().id(),auth.getPrivate());
        assertThrows(AuthzException.class,()->MarketingHandoffFirstView.verifyProof(request,otherPermit,proof,trust,now));
        var empty=MarketingHandoffFirstView.prove(request,permit,List.of(),trust,now,customer.getPrivate());
        assertEquals(MarketingHandoffFirstView.Coverage.PROVEN_EMPTY_INQUIRIES_ONLY,empty.coverage());
        assertThrows(AuthzException.class,()->new MarketingHandoffFirstView.Trust(trust.marketing(),
                new MarketingHandoffFirstView.Key("distinct-id-same-key",marketing.getPublic()),trust.customer()));
    }
}
