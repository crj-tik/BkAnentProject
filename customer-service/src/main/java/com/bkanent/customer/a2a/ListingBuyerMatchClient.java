package com.bkanent.customer.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.listing.ListingBuyerMatchRead;
import com.bkanent.common.listing.ListingSnapshotFactory;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 仅原当前 Customer 已验 A2A 任务使用的受签 Listing 读，不复制用户 bearer 或伪造 HTTP 授权。 */
@Component
public final class ListingBuyerMatchClient {
    @DubboReference(check=false,parameters={"serialization=fastjson2ctor"})
    private ListingBusinessSourceRpcService source;
    private final String keyId,secret;
    public ListingBuyerMatchClient(@Value("${customer.listing-read.key-id:customer-read-current}") String keyId,
                                   @Value("${customer.listing-read.signing-secret:}") String secret){this.keyId=keyId;this.secret=secret;}
    ListingBuyerMatchRead.Reply read(long customerId,ListingBuyerMatchRead.Query query){
        var lease=A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String operation=lease.requireDelegatedOperation();
        if(!"customer.match.own".equals(operation)&&!"customer.match.all".equals(operation))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var context=lease.authorizationContext();
        lease.requireOperation(context.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        if(context.companyId()==null||context.companyId()<=0)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if(source==null||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)throw unavailable();
        long now=Instant.now().getEpochSecond(),expires=Math.min(context.expiresAtEpochSecond(),
                Math.min(context.runHardDeadlineEpochSecond(),lease.freshness().notAfterEpochSecond()));
        if(expires<=now)throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        String id=UUID.randomUUID().toString();
        var request=new RagContextAuthorizedBuyerMatchReadRequest(1,id,customerId,operation,query,context,lease.freshness());
        String hash=RagCanonicalHash.requestHash(request);
        var envelope=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,"listing-master-service","customer-service",
                RagOperation.READ,id,hash,RagActorMode.USER,context.actorId(),now,expires,null,null),secret.getBytes(StandardCharsets.UTF_8));
        ListingBuyerMatchRead.Reply reply;
        try {reply=source.buyerMatchRead(request,envelope);}
        catch(RagException rejected){throw rejected;}catch(RuntimeException failure){throw unavailable();}
        lease.verify();
        verifyReply(reply,id,hash,context.actorId(),now,expires);
        lease.verify();return reply;
    }

    ListingBuyerMatchRead.Reply readRecord(long customerId,ListingBuyerMatchRead.Query query){return readRecord(customerId,query,false);}
    ListingBuyerMatchRead.Reply readRecord(long customerId,ListingBuyerMatchRead.Query query,boolean history){
        var authorization=com.bkanent.common.authz.AuthzRequestScope.requireCurrent();
        var context=authorization.context();
        String operation=com.bkanent.common.authz.AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own";
        com.bkanent.common.authz.AuthzRequestScope.requireOperation(operation);
        com.bkanent.common.authz.AuthzRequestScope.requireOperation(com.bkanent.common.authz.AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
        if(!query.check()||context.companyId()==null||context.companyId()<=0)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if(source==null||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)throw unavailable();
        long now=Instant.now().getEpochSecond(),expires=Math.min(context.expiresAtEpochSecond(),
                Math.min(context.runHardDeadlineEpochSecond(),authorization.freshness().notAfterEpochSecond()));
        if(expires<=now)throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        String id=UUID.randomUUID().toString();
        var request=new RagAuthorizedBuyerMatchRecordCheck(1,id,customerId,operation,query,
                com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(authorization),history);
        String hash=RagCanonicalHash.requestHash(request);
        var envelope=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,"listing-master-service","customer-service",
                RagOperation.READ,id,hash,RagActorMode.USER,context.actorId(),now,expires,null,null),secret.getBytes(StandardCharsets.UTF_8));
        ListingBuyerMatchRead.Reply reply;
        try {reply=source.buyerMatchRecordCheck(request,envelope,authorization);}
        catch(RagException rejected){throw rejected;}catch(RuntimeException failure){throw unavailable();}
        com.bkanent.common.authz.AuthzRequestScope.requireCurrent();
        verifyReply(reply,id,hash,context.actorId(),now,expires);
        com.bkanent.common.authz.AuthzRequestScope.requireCurrent();
        return reply;
    }

    private void verifyReply(ListingBuyerMatchRead.Reply reply,String id,String hash,String actor,long now,long expires){
        if(reply==null||!id.equals(reply.requestId())||reply.proof()==null
                ||reply.proof().actorMode()!=RagActorMode.USER||!actor.equals(reply.proof().actorId())
                ||reply.proof().expiresAtEpochSecond()>expires)throw unavailable();
        RagRequestSigner.verify(reply.proof(),RagCanonicalHash.buyerMatchReplyHash(hash,reply),"customer-service",RagOperation.READ,id,null,
                new RagSigningKey(keyId,"listing-master-service",null,Set.of(RagOperation.READ),secret.getBytes(StandardCharsets.UTF_8)),Instant.now());
        // 事实摘要必须与实际回执内容一致，不能把签名正确的旧摘要贴到别的房源资料上。
        for(var item:reply.items())if(item.snapshot()!=null){
            var snapshot=item.snapshot();
            if(!item.listingRef().equals(snapshot.listingRef())
                    ||!snapshot.contentHash().equals(ListingSnapshotFactory.contentHash(snapshot.listingRef(),snapshot.dataMode(),snapshot.datasetId(),snapshot.facts()))
                    ||snapshot.observedAt().getEpochSecond()<now||snapshot.observedAt().getEpochSecond()>Instant.now().getEpochSecond()+1)
                throw unavailable();
        }
    }
    private static RagException unavailable(){return new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);}
}
