package com.bkanent.listing.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioManagedListingRef;
import com.bkanent.common.rag.*;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.service.ListingManagementService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import static com.bkanent.common.listing.StudioManagedListingRef.*;

/** 不代理管理接口，只读取明确引用的单套，沿用原管理详情的授权范围。 */
@Component
@ConditionalOnProperty(name="listing.studio.v3.enabled",havingValue="true")
public final class StudioManagedListingRead {
    private final ListingManagementService listings;
    private final ListingRagProperties transport;
    private final ListingAuthorizationProperties authority;
    private com.bkanent.listing.source.ListingBusinessSourceService generationSources;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindGenerationSources(com.bkanent.listing.source.ListingBusinessSourceService source){generationSources=source;}
    public StudioManagedListingRead(ListingManagementService listings,ListingRagProperties transport,ListingAuthorizationProperties authority){
        this.listings=listings;this.transport=transport;this.authority=authority;
    }
    public Reply read(Request req,RagAuthEnvelope caller,AuthzResponse auth){
        if(!authority.isEnabled() || req==null || auth==null || auth.context()==null || auth.freshness()==null || caller==null
                || !CONSUMER.equals(caller.callerService()) || caller.actorMode()!=RagActorMode.USER
                || !CONSUMER.equals(auth.context().audience()) || !auth.context().actorId().equals(caller.actorId())
                || !req.authorizationHash().equals(AuthzCanonicalHash.signedResponseHash(auth))) throw denied();
        var peer=transport.getTrustedCallers().get(caller.keyId());
        if(peer==null || !CONSUMER.equals(peer.getCallerService()) || peer.getSecret()==null
                || caller.expiresAtEpochSecond()>Math.min(auth.context().expiresAtEpochSecond(),
                   Math.min(auth.context().runHardDeadlineEpochSecond(),auth.freshness().notAfterEpochSecond())))throw denied();
        var key=peer.getSecret().getBytes(StandardCharsets.UTF_8);
        RagRequestSigner.verify(caller,req.digest(),PROVIDER,RagOperation.READ,req.requestId(),null,
                new RagSigningKey(caller.keyId(),CONSUMER,null,Set.of(RagOperation.READ),key),Instant.now());
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(auth,CONSUMER,authority.decodedAuthorityPublicKeys(),Instant.now())){
            if(req.ownOnly()){
                AuthzRequestScope.requireOperation(com.bkanent.common.marketing.StudioMarketingGeneration.OPERATION);
                AuthzRequestScope.requireOperation("listing.read");
            }else AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
            Fact fact;
            try{fact=req.ownOnly()?listings.managedStudioOwnRef(req.listingId()):listings.managedStudioRef(req.listingId());} catch(IllegalArgumentException absent){throw new RagException(RagErrorCode.NOT_FOUND);}
            if(fact==null || fact.listingId()!=req.listingId())throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            if(req.expectedVersion()!=null && req.expectedVersion()!=fact.rowVersion())throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
            if(req.ownOnly()){
                if(req.expectedVersion()==null||generationSources==null)throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
                var ref=new com.bkanent.common.listing.ListingRef("legacy-local",Long.toString(req.listingId()));
                var item=generationSources.readStudioOwnWorkflowSnapshot(ref);
                if(item==null||item.status()!=com.bkanent.common.listing.ListingSourceStatus.CURRENT||item.snapshot()==null)
                    throw new RagException(RagErrorCode.NOT_FOUND);
                var after=listings.managedStudioOwnRef(req.listingId());
                if(!fact.equals(after)||!("listing-v"+fact.rowVersion()).equals(item.snapshot().revision()))
                    throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
                // 仅原营销事实窄投影 (精确元金额/面积/户型/状态/标题)，管理版本与规范摘要由同一签名响应绑定。
                fact=new Fact(fact.listingId(),fact.rowVersion(),fact.status(),fact.title(),item.snapshot());
            }
            AuthzRequestScope.requireCurrent();
            var now=Instant.now().getEpochSecond();
            if(caller.expiresAtEpochSecond()<=now)throw denied();
            return new Reply(fact,RagRequestSigner.sign(new RagAuthEnvelope(1,caller.keyId(),CONSUMER,PROVIDER,
                    RagOperation.READ,req.requestId(),StudioManagedListingRef.responseDigest(req,fact),
                    RagActorMode.USER,caller.actorId(),now,caller.expiresAtEpochSecond(),null,null),key));
        }
    }
    private static RagException denied(){return new RagException(RagErrorCode.AUTHENTICATION_FAILED);}
}
