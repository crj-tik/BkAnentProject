package com.bkanent.interview.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.interview.OwnerTradeInterview;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.bkanent.interview.security.InterviewAuthorizationScope;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Component
public class InterviewOwnerTradeSourceClient {
    static final String KEY = "interview-owner-trade-current";
    @DubboReference(check=false,timeout=2500,retries=0,parameters={"serialization=fastjson2ctor"})
    private ListingBusinessSourceRpcService listing;
    @DubboReference(check=false,timeout=2500,retries=0,parameters={"serialization=fastjson2ctor"})
    private CustomerProfileVerifyRpcService customer;
    private final boolean enabled;
    private final byte[] listingSecret,customerSecret;

    public InterviewOwnerTradeSourceClient(@Value("${interview.owner-trade.enabled:false}") boolean enabled,
             @Value("${interview.owner-trade.listing-secret:}") String listingSecret,
             @Value("${interview.owner-trade.customer-secret:}") String customerSecret){
        this.enabled=enabled;
        this.listingSecret=listingSecret.getBytes(StandardCharsets.UTF_8);
        this.customerSecret=customerSecret.getBytes(StandardCharsets.UTF_8);
    }

    record StudioCall(com.bkanent.common.interview.StudioOwnerTrade.Access access,AuthzResponse auth,java.util.Map<String,java.security.PublicKey> keys){
        AuthzResponse current(){access.verify(auth,keys,Instant.now());return auth;}
    }
    public AuthzResponse requireCaller(OwnerTradeInterview.Purpose purpose){return requireCaller(purpose,null);}
    AuthzResponse requireCaller(OwnerTradeInterview.Purpose purpose,StudioCall scoped) {
        var auth=scoped==null?InterviewAuthorizationScope.requireGatewayResponse():scoped.current();
        var context=auth.context();
        if (!enabled || listingSecret.length<32 || customerSecret.length<32 || listing==null || customer==null)
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        for(String op: Set.of(purpose.operation(),OwnerTradeInterview.MATERIAL,OwnerTradeInterview.CUSTOMER_READ)){
            if(!AuthzOperationPolicy.allows(op,context.allowedOperations(),auth.snapshot().permissions()))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        if(context.companyId()==null||context.companyId()<=0||context.businessIdentities().getOrDefault("BROKER",0L)<=0
                ||scoped==null&&(context.sessionId()!=null||context.runId()!=null))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return auth;
    }

    public OwnerTradeInterview.Facts qualify(long listingId,UUID signingId,UUID completionId,
                                             OwnerTradeInterview.Purpose purpose) {
        return qualify(listingId,signingId,completionId,purpose,null);
    }
    OwnerTradeInterview.Facts qualify(long listingId,UUID signingId,UUID completionId,OwnerTradeInterview.Purpose purpose,StudioCall scoped){
        AuthzResponse auth=scoped==null?requireCaller(purpose):requireCaller(purpose,scoped);
        try {
            var first=readListing(auth,listingId,signingId,completionId,purpose,scoped);
            var request=new OwnerTradeInterview.OwnerRequest(UUID.randomUUID().toString(),first.sellerProfileId(),
                    first.attestationId(),first.identityRevision(),first.companyId(),first.sourceRef(),purpose,
                    AuthzCanonicalHash.signedResponseHash(auth));
            var wire=sign(auth,OwnerTradeInterview.CUSTOMER,request.requestId(),scoped==null?request.hash():scoped.access().hash("customer",request.hash()),customerSecret,scoped);
            var reply=scoped==null?customer.verifyOwnerTradeInterview(request,wire,auth):customer.verifyStudioOwnerTradeSource(request,wire,auth,scoped.access());
            if(reply==null)throw unavailable();
            verify(wire,reply.proof(),OwnerTradeInterview.CUSTOMER,
                    OwnerTradeInterview.ownerProofHash(wire.requestHash(),reply.verified()),customerSecret);
            if(!reply.verified())throw denied();
            // 跨域校验后再查成交真源，发生作废、权限变化或者版本漂移时绝不创建旧结果的场次。
            var finalFacts=readListing(auth,listingId,signingId,completionId,purpose,scoped);
            if(!finalFacts.equals(first))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            if(scoped==null)requireCaller(purpose);else requireCaller(purpose,scoped);
            return finalFacts;
        } catch(AuthzException exact){throw exact;}
        catch(RagException failure){
            throw switch(failure.code()){
                case FORBIDDEN,NOT_FOUND,ENDPOINT_POLICY_DENIED -> denied();
                case SOURCE_VERSION_CONFLICT,INDEX_CONFLICT -> new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                case AUTHENTICATION_EXPIRED -> new AuthzException(AuthzErrorCode.EXPIRED);
                case AUTHENTICATION_FAILED -> new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
                default -> unavailable();
            };
        } catch(RuntimeException failure){throw unavailable();}
    }

    private OwnerTradeInterview.Facts readListing(AuthzResponse auth,long listingId,UUID signingId,UUID completionId,
                                                   OwnerTradeInterview.Purpose purpose,StudioCall scoped){
        var req=new OwnerTradeInterview.TradeRequest(UUID.randomUUID().toString(),listingId,signingId,completionId,
                purpose,AuthzCanonicalHash.signedResponseHash(auth));
        var wire=sign(auth,OwnerTradeInterview.LISTING,req.requestId(),scoped==null?req.hash():scoped.access().hash("listing",req.hash()),listingSecret,scoped);
        var reply=scoped==null?listing.ownerTradeInterview(req,wire,auth):listing.studioOwnerTradeSource(req,wire,auth,scoped.access());
        if(reply==null)throw unavailable();
        var facts=reply.facts();
        verify(wire,reply.proof(),OwnerTradeInterview.LISTING,facts.proofHash(wire.requestHash()),listingSecret);
        if(facts.listingId()!=listingId||!facts.signingId().equals(signingId)||!facts.completionId().equals(completionId)
                ||facts.companyId()!=auth.context().companyId())throw denied();
        if(scoped!=null)scoped.access().target().check(facts);
        return facts;
    }

    private RagAuthEnvelope sign(AuthzResponse auth,String service,String requestId,String hash,byte[] secret,StudioCall scoped){
        long now=Instant.now().getEpochSecond();
        long expiry=Math.min(now+25,AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness()));
        if(scoped!=null&&scoped.access().write())expiry=Math.min(expiry,scoped.access().delegation().deadline());
        if(expiry<=now)throw new AuthzException(AuthzErrorCode.EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1,KEY,service,OwnerTradeInterview.CALLER,RagOperation.READ,
                requestId,hash,RagActorMode.USER,auth.context().actorId(),now,expiry,null,null),secret);
    }
    private void verify(RagAuthEnvelope request,RagAuthEnvelope proof,String provider,String hash,byte[] secret){
        RagRequestSigner.verify(proof,hash,OwnerTradeInterview.CALLER,RagOperation.READ,request.requestId(),null,
                new RagSigningKey(KEY,provider,null,Set.of(RagOperation.READ),secret),Instant.now());
        if(proof.actorMode()!=RagActorMode.USER||!proof.actorId().equals(request.actorId())
                ||proof.issuedAtEpochSecond()<request.issuedAtEpochSecond()
                ||proof.expiresAtEpochSecond()>request.expiresAtEpochSecond())throw denied();
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
