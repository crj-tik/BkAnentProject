package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HrHandoffReviewReplayWireTest {
    @Test void anotherSignedTransportCanContinueOnlyTheOriginalCommittedWorkflow() throws Exception {
        var generator=KeyPairGenerator.getInstance("Ed25519");
        var authKey=generator.generateKeyPair(); var marketingKey=generator.generateKeyPair();
        var auth=new Pin("replay-auth",authKey.getPublic());
        var marketing=new Pin("replay-marketing",marketingKey.getPublic());
        var now=Instant.parse("2026-12-21T09:00:04Z"); long at=now.getEpochSecond();
        String manifest="exact-replay-test-manifest", source=digest("only-current-domain-source");
        var target=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,105,digest("original-hr-request")),881,1,digest(manifest));
        var accept=seal(Action.RECIPIENT_ACCEPT,target,UUID.randomUUID(),105,403,digest("accept-transport"),target.manifestDigest(),at-3,auth,authKey.getPrivate());
        var approvalId=UUID.randomUUID();
        var review=seal(Action.INDEPENDENT_REVIEW,target,approvalId,213,403,digest("first-gateway-attempt"),
                stable(target,accept),at-2,auth,authKey.getPrivate());
        var prepared=new EnumMap<Domain,String>(Domain.class);
        for(var domain:Domain.values())prepared.put(domain,digest("verified-prepare:"+domain));
        String approved=stable(target,review);
        String continuation=digest(approved+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(prepared::get).toList()));
        UUID action=HrHandoffAuthorityRpc.activationKey(target,approvalId);
        String retry=digest("second-gateway-attempt");
        assertNotEquals(review.originalRequestDigest(),retry);
        var active=seal(Action.ACTIVATE,target,action,213,403,retry,continuation,at-1,auth,authKey.getPrivate());
        assertEquals(403,listing(target,manifest,source,approved,prepared,accept,review,active,at,marketing,marketingKey.getPrivate()).verify(marketing,auth,now));
        assertEquals(403,agent(target,manifest,source,approved,prepared,accept,review,active,at,marketing,marketingKey.getPrivate()).verify(marketing,auth,now));
        // 都是独立 Auth 真签样本：不同业务审批、独审人、接手身份或准备链不能借用重放。
        for(var invalid:java.util.List.of(
                seal(Action.ACTIVATE,target,HrHandoffAuthorityRpc.activationKey(target,UUID.randomUUID()),213,403,retry,continuation,at-1,auth,authKey.getPrivate()),
                seal(Action.ACTIVATE,target,action,214,403,retry,continuation,at-1,auth,authKey.getPrivate()),
                seal(Action.ACTIVATE,target,action,213,404,retry,continuation,at-1,auth,authKey.getPrivate()),
                seal(Action.ACTIVATE,target,action,213,403,retry,digest("wrong-prepared-chain"),at-1,auth,authKey.getPrivate()))) {
            assertThrows(AuthzException.class,()->listing(target,manifest,source,approved,prepared,accept,review,invalid,at,marketing,marketingKey.getPrivate()).verify(marketing,auth,now));
            assertThrows(AuthzException.class,()->agent(target,manifest,source,approved,prepared,accept,review,invalid,at,marketing,marketingKey.getPrivate()).verify(marketing,auth,now));
        }
    }
    private static String stable(Target t,UserSeal s) {
        return digest(s.action().name()+"\n"+t.binding()+"\n"+s.actor()+"\n"+s.request()+"\n"+s.previousStep());
    }
    private static UserSeal seal(Action op,Target t,UUID id,long actor,long broker,String ingress,String prior,long at,Pin pin,PrivateKey signer){
        var u=new UserSeal(op,t.binding(),id,actor,broker,ingress,prior,at,at+8,pin.id(),null);
        var signature=ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:auth:"+purposeToken(op),AuthzContract.ALGORITHM,u.bytes(),signer));
        return new UserSeal(op,t.binding(),id,actor,broker,ingress,prior,at,at+8,pin.id(),signature);
    }
    private static HrHandoffListingVacantRpc.Order listing(Target t,String manifest,String source,String approved,Map<Domain,String> p,UserSeal a,UserSeal r,UserSeal act,long at,Pin m,PrivateKey key){
        return HrHandoffListingVacantRpc.sign(Effect.EFFECTIVE,t,manifest,approved,source,UUID.randomUUID(),at,at+8,a,r,act,p,m,key);
    }
    private static HrHandoffAgentExecutionRpc.Order agent(Target t,String manifest,String source,String approved,Map<Domain,String> p,UserSeal a,UserSeal r,UserSeal act,long at,Pin m,PrivateKey key){
        return HrHandoffAgentExecutionRpc.sign(Effect.EFFECTIVE,t,manifest,approved,source,UUID.randomUUID(),at,at+8,a,r,act,p,m,key);
    }
}
