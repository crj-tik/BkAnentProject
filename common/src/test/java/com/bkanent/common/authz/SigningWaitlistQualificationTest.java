package com.bkanent.common.authz;

import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static com.bkanent.common.authz.SigningWaitlistQualification.*;
import static org.junit.jupiter.api.Assertions.*;

class SigningWaitlistQualificationTest {
    @Test void verdictDoesNotAuthorizeAnotherIssuerVersionOrRequest() throws Exception {
        var keys=KeyPairGenerator.getInstance("Ed25519");var auth=keys.generateKeyPair();var customer=keys.generateKeyPair();
        var listing=keys.generateKeyPair();var now=Instant.ofEpochSecond(2_000_000_000L);
        var b=new Party(18,UUID.randomUUID().toString(),1);var s=new Party(19,UUID.randomUUID().toString(),2);
        var entry=new Target(UUID.randomUUID(),3,14,UUID.randomUUID(),50,881,105,205,103,203,Mode.DUAL,b,s,"a".repeat(64));
        var changed=new Target(entry.order(),4,entry.listing(),entry.saleReview(),50,881,105,205,103,203,Mode.DUAL,b,s,"a".repeat(64));
        var op=AuthzRpcOperation.CHECK_SIGNING_WAITLIST_BROKER;
        var q=AuthzSignature.sign(new CallerProof(LISTING,AUTH,op,entry.order().toString(),entry.digest(),java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),
                now.getEpochSecond(),now.getEpochSecond()+8,AuthzContract.ALGORITHM,"listing-test",null),listing.getPrivate());
        var q2=AuthzSignature.sign(new CallerProof(LISTING,AUTH,op,entry.order().toString(),entry.digest(),java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("b".repeat(32).getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                now.getEpochSecond(),now.getEpochSecond()+8,AuthzContract.ALGORITHM,"listing-test",null),listing.getPrivate());
        var a=SignedResult.sign(AUTH,entry,q,Outcome.ELIGIBLE,now,"auth-test",auth.getPrivate());
        assertEquals(Outcome.ELIGIBLE,a.verify(AUTH,entry,q,Map.of("auth-test",auth.getPublic()),now));
        assertThrows(AuthzException.class,()->a.verify(AUTH,changed,q,Map.of("auth-test",auth.getPublic()),now));
        assertThrows(AuthzException.class,()->a.verify(AUTH,entry,q2,Map.of("auth-test",auth.getPublic()),now));
        assertThrows(AuthzException.class,()->a.verify(CUSTOMER,entry,q,Map.of("auth-test",auth.getPublic()),now));
        assertThrows(AuthzException.class,()->a.verify(AUTH,entry,q,Map.of("auth-test",customer.getPublic()),now));
        assertThrows(AuthzException.class,()->a.verify(AUTH,entry,q,Map.of("auth-test",auth.getPublic()),now.plusSeconds(8)));
        var unknown=SignedResult.sign(AUTH,entry,q,Outcome.UNKNOWN,now,"auth-test",auth.getPrivate());
        assertEquals(Outcome.UNKNOWN,unknown.verify(AUTH,entry,q,Map.of("auth-test",auth.getPublic()),now));
    }
}
