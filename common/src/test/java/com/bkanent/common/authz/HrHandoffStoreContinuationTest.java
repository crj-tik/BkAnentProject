package com.bkanent.common.authz;

import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.digest;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HrHandoffStoreContinuationTest{
    @Test void exactOriginalMemberRunAndPurposeDoNotReuseGenericVisibilityOrAnotherActorsProof() throws Exception {
        var listing=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var marketing=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var now=Instant.now();
        var ref=UUID.randomUUID();
        var key=new HrHandoffStoreContinuation(ref,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE,UUID.randomUUID(),"12ab34cd56ef");
        assertTrue(key.run().length()<128);assertEquals(key,HrHandoffStoreContinuation.parse(key.run()));
        assertNull(HrHandoffStoreContinuation.parse("normal-old-private-run"));
        assertThrows(AuthzException.class,()->HrHandoffStoreContinuation.parse(key.run().replace(".12ab34cd56ef",".XYZ")));
        var base=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,ref,key.caseVersion(),digest("target"),
                digest("listing aggregate"),now,"listing",listing.getPrivate());
        var exact=HrHandoffEffectiveVisibilityRpc.StoreQuery.sign(base,key.run(),"MARKETING_DRAFT_CREATE",50,881,105,403,
                digest("real ingress"),listing.getPrivate());
        var different=HrHandoffEffectiveVisibilityRpc.StoreQuery.sign(base,key.run(),"MARKETING_DRAFT_CONFIRM",50,881,105,403,
                digest("real ingress"),listing.getPrivate());
        var listingPin=new Pin("listing",listing.getPublic());var marketPin=new Pin("market",marketing.getPublic());
        exact.verify(listingPin,now);
        var permission=HrHandoffEffectiveVisibilityRpc.Proof.signStore(exact,now,"market",marketing.getPrivate());
        permission.verifyStore(exact,marketPin,now);
        assertThrows(AuthzException.class,()->permission.verifyStore(different,marketPin,now));
        var wrongActor=new HrHandoffEffectiveVisibilityRpc.StoreQuery(base,key.run(),exact.purpose(),50,881,214,414,
                exact.ingress(),exact.signature());
        assertThrows(AuthzException.class,()->wrongActor.verify(listingPin,now));
        var another=new HrHandoffStoreContinuation(ref,key.caseVersion(),key.listing(),key.listingVersion(),UUID.randomUUID(),key.nonce());
        var wrongDraft=new HrHandoffEffectiveVisibilityRpc.StoreQuery(base,another.run(),exact.purpose(),50,881,105,403,
                exact.ingress(),exact.signature());
        assertThrows(AuthzException.class,()->wrongDraft.verify(listingPin,now));
        assertThrows(AuthzException.class,()->permission.verify(base,marketPin,now));
        var generic=HrHandoffEffectiveVisibilityRpc.Proof.sign(base,now,"market",marketing.getPrivate());
        assertThrows(AuthzException.class,()->generic.verifyStore(exact,marketPin,now));
    }
}
