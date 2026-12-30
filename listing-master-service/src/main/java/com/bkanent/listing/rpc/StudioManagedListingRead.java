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
            AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
            Fact fact;
            try{fact=listings.managedStudioRef(req.listingId());} catch(IllegalArgumentException absent){throw new RagException(RagErrorCode.NOT_FOUND);}
            if(fact==null || fact.listingId()!=req.listingId())throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            if(req.expectedVersion()!=null && req.expectedVersion()!=fact.rowVersion())throw new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);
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
