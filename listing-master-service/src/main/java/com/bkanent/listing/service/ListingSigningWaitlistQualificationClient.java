package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.SigningWaitlistQualification.*;
import com.bkanent.common.rpc.ListingSigningIdentityRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 后台只复核现成候补，不持经纪人票据、不代提交。 */
@Component
@ConditionalOnProperty(name=ListingSigningWaitlist.SWITCH,havingValue="true")
class ListingSigningWaitlistQualificationClient {
    @DubboReference(check=false,version="1.0",group="authorization",retries=0,timeout=1200,parameters={"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService auth;
    @DubboReference(check=false,retries=0,timeout=1200,parameters={"serialization=fastjson2ctor"})
    private ListingSigningIdentityRpcService customer;
    private final String keyId;
    private final PrivateKey key;
    private final Map<String,PublicKey> authKeys,customerKeys;
    private final SecureRandom nonceSource=new SecureRandom();
    private final Clock clock=Clock.systemUTC();
    ListingSigningWaitlistQualificationClient(Environment env,ListingAuthorizationProperties ingress){
        if(!ingress.isEnabled())throw new IllegalStateException("签约候补必须使用正式签名入口");
        String p="listing.signing-waitlist.current-proof.";
        keyId=env.getRequiredProperty(p+"key-id");
        key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(p+"private-key-file")));
        authKeys=ingress.decodedAuthorityPublicKeys();
        var customerKey=ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"customer-public-key"));
        if(authKeys.isEmpty()||authKeys.containsValue(customerKey))
            throw new IllegalStateException("候补经纪与档案事实必须分别签发");
        customerKeys=Map.of(env.getRequiredProperty(p+"customer-key-id"),customerKey);
    }
    Outcome verdict(Target item){
        try {
            var broker=request(item,SigningWaitlistQualification.AUTH,AuthzRpcOperation.CHECK_SIGNING_WAITLIST_BROKER);
            var a=auth.checkSigningWaitlistBroker(item,broker);
            Outcome who=a.verify(SigningWaitlistQualification.AUTH,item,broker,authKeys,clock.instant());
            if(who!=Outcome.ELIGIBLE)return who;
            var profiles=request(item,SigningWaitlistQualification.CUSTOMER,AuthzRpcOperation.CHECK_SIGNING_WAITLIST_CUSTOMER);
            var c=customer.checkSigningWaitlistFacts(item,profiles);
            var facts=c.verify(SigningWaitlistQualification.CUSTOMER,item,profiles,customerKeys,clock.instant());
            a.verify(SigningWaitlistQualification.AUTH,item,broker,authKeys,clock.instant());
            return facts;
        }catch(RuntimeException unknown){return Outcome.UNKNOWN;}
    }
    private CallerProof request(Target target,String service,AuthzRpcOperation op){
        byte[] nonce=new byte[32];nonceSource.nextBytes(nonce);
        long now=clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(SigningWaitlistQualification.LISTING,service,op,target.order().toString(),target.digest(),
                Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),now,now+8,AuthzContract.ALGORITHM,keyId,null),key);
    }
}
