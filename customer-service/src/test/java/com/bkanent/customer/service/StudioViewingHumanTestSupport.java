package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerAuthorizationProperties;
import com.bkanent.customer.rpc.StudioCustomerViewingRead;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.viewing.StudioViewingHuman.*;

/** 与原签名HTTP测试同权威密钥，调用新增独立只读回执传输。 */
final class StudioViewingHumanTestSupport {
    static final String KEY="human-viewing-test",SECRET="isolated-customer-studio-human-proof-key-123456";
    final StudioCustomerViewingRead service;final KeyPair authority;
    StudioViewingHumanTestSupport(KeyPair keys,CustomerActualViewingService formal,CustomerTemporaryActualViewingService temporary,CustomerActualViewingFeedbackService feedback){
        authority=keys;var props=new CustomerAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of("f",ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        service=new StudioCustomerViewingRead(formal,temporary,feedback,props,KEY,SECRET);
    }
    Fact read(Ref ref,Long expected,Long listing,String version,String action,long actor,long broker,List<String> operations){
        var now=Instant.now();long at=now.getEpochSecond();String user=Long.toString(actor);
        var identities=Map.of("BROKER",broker,"COMPANY",100L,"ORG_STORE",900L);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(user,1,1,false,operations,null,identities,AuthzContract.ALGORITHM,"f",null),authority.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snapshot);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var context=AuthzSignature.sign(new AuthorizationContext(user,1,0,hash,operations,AGENT,UUID.randomUUID().toString(),null,null,
            "a".repeat(64),"b".repeat(64),nonce,at,at+60,at+60,identities,AuthzContract.ALGORITHM,"f",null),authority.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(user,1,0,AuthorizationStatus.ACTIVE,hash,at,at+30,nonce,AuthzContract.ALGORITHM,"f",null),authority.getPrivate());
        var auth=new AuthzResponse(snapshot,context,freshness);
        var req=new Request(UUID.randomUUID().toString(),ref,expected,listing,version,action,AuthzCanonicalHash.signedResponseHash(auth));byte[] key=SECRET.getBytes(StandardCharsets.UTF_8);
        var proof=RagRequestSigner.sign(new RagAuthEnvelope(1,KEY,CUSTOMER,AGENT,RagOperation.READ,req.requestId(),req.digest(),RagActorMode.USER,user,at,at+15,null,null),key);
        var reply=service.read(req,proof,auth);
        RagRequestSigner.verify(reply.proof(),responseDigest(req,reply.fact()),AGENT,RagOperation.READ,req.requestId(),null,
            new RagSigningKey(KEY,CUSTOMER,null,Set.of(RagOperation.READ),key),Instant.now());return reply.fact();
    }
}
