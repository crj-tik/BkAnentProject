package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

@Component
@ConditionalOnExpression("${marketing.publication.application-v2-queue.enabled:false} || ${marketing.publication.application-v2-site.enabled:false}")
class AcceptedPublicationListingSource {
    @DubboReference(check=false,parameters={"serialization=fastjson2ctor"})
    private ListingBusinessSourceRpcService listings;
    @Value("${marketing.listing-read.key-id:marketing-read-current}")
    private String keyId;
    @Value("${marketing.listing-read.signing-secret:}")
    private String secret;

    void verify(UUID application,String command,PublicationApplicationAuthorization.ReadyForAtomicAcceptance proof,
                PublicationApplicationV2.Principal actor) {
        verify(application,command,proof,actor,1);
    }

    void verify(UUID application,String command,PublicationApplicationAuthorization.ReadyForAtomicAcceptance proof,
                PublicationApplicationV2.Principal actor,int version) {
        var auth=AuthzRequestScope.requireCurrent();
        var orig=AuthzRequestScope.requireOriginalIngress();
        var source=proof.source();
        long now=Instant.now().getEpochSecond(),expires=Math.min(now+10,
                Math.min(auth.context().expiresAtEpochSecond(),auth.freshness().notAfterEpochSecond()));
        if(listings==null||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32||expires<=now)
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var request=new ListingAcceptedPublicationCheck(version,UUID.randomUUID().toString(),application.toString(),command,
                actor.company(),actor.department(),actor.actor(),proof.scope().applicantUserId(),Long.parseLong(source.listingId()),
                Long.parseLong(source.version().substring(9)),source.digest(),AuthzCanonicalHash.signedResponseHash(auth),
                AuthzCanonicalHash.requestBindingHash(orig.binding()),orig.credentialDigest());
        var signed=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,"listing-master-service",ListingAcceptedPublicationCheck.MARKETING,
                RagOperation.READ,request.requestId(),RagCanonicalHash.requestHash(request),RagActorMode.USER,
                Long.toString(actor.actor()),now,expires,null,null),secret.getBytes(StandardCharsets.UTF_8));
        boolean current;
        try{current=listings.checkAcceptedPublication(request,signed,auth,orig.binding());}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
        if(!current)throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
}
