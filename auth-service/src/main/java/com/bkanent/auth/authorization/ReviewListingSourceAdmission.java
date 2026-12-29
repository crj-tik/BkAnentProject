package com.bkanent.auth.authorization;
import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** 原真人、本店、原月、仅报表读取操作；独立复盘读权是既有前置，不授写或跨店。 */
public final class ReviewListingSourceAdmission {
    private final AuthorizationRepository repo;
    private final Map<String,PublicKey> authority,platform;
    private final Clock clock;
    public ReviewListingSourceAdmission(AuthorizationRepository repo,Map<String,PublicKey> authority,Map<String,PublicKey> platform,Clock clock){
        this.repo=repo;this.authority=Map.copyOf(authority);this.platform=Map.copyOf(platform);this.clock=clock;
    }
    public ReviewListingSourceScope.Receipt verify(ReviewListingSourceScope.Target target,RequestBinding original,String credential,
            AuthzResponse ingress,CallerProof proof,String keyId,PrivateKey key){
        if(target==null||original==null||credential==null||ingress==null||proof==null)throw denied();
        var now=clock.instant();
        AuthzSignature.verifyCallerProof(proof,ReviewListingSourceScope.CALLER,ReviewListingSourceScope.AUTH,ReviewListingSourceScope.ADMIT,
                proof.requestId(),ReviewListingSourceScope.callerHash(target,ingress,original),proof.nonce(),
                Set.of(ReviewListingSourceScope.ADMIT),platform,now);
        try(var entry=AuthzRequestScope.verifyAndOpenForwarded(ingress,ReviewListingSourceScope.CALLER,authority,now)){
            ReviewListingSourceScope.requireOriginal(target,ingress,original,credential,now);
            AuthzRequestScope.requireOperation(ReviewListingSourceScope.OP);AuthzRequestScope.requireOperation(ReviewListingSourceScope.REVIEW_READ);
            var context=ingress.context();long actor=AuthzRequestScope.actorId();
            if(proof.requestId().equals(original.requestId())||proof.nonce().equals(original.nonce())||proof.issuedAtEpochSecond()<context.issuedAtEpochSecond()
                    ||proof.expiresAtEpochSecond()>Math.min(original.expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(context,ingress.snapshot(),ingress.freshness())))throw denied();
            return repo.withWriterLock(()->{
                var at=clock.instant();
                ReviewListingSourceScope.requireOriginal(target,ingress,original,credential,at);
                AuthzSignature.verifyCallerProof(proof,ReviewListingSourceScope.CALLER,ReviewListingSourceScope.AUTH,ReviewListingSourceScope.ADMIT,
                        proof.requestId(),ReviewListingSourceScope.callerHash(target,ingress,original),proof.nonce(),Set.of(ReviewListingSourceScope.ADMIT),platform,at);
                if(!repo.roleOnlyMode())throw denied();
                var current=repo.snapshot(actor,at).orElseThrow(ReviewListingSourceAdmission::denied);
                var ids=current.businessIdentities();
                Long company=ids.get(AuthzContract.COMPANY_IDENTITY),org=ids.get(AuthzContract.ORG_STORE_IDENTITY),store=ids.get("STORE");
                if(!"ACTIVE".equals(current.status())||current.permissionRevision()!=context.permissionRevision()||current.credentialEpoch()!=context.credentialEpoch()
                        ||!current.permissions().containsAll(Set.of(ReviewListingSourceScope.OP,ReviewListingSourceScope.REVIEW_READ))
                        ||company==null||company<=0||org==null||org<=0||store==null||store<=0
                        ||!company.equals(context.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        ||!org.equals(context.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                        ||!store.equals(context.businessIdentities().get("STORE"))||!repo.hasUniqueCurrentStore(actor,company,org,at))throw denied();
                if(!repo.consumeNonce(proof.callerService(),proof.keyId(),AuthzCanonicalHash.bodyHash(proof.nonce().getBytes(StandardCharsets.US_ASCII)),
                        at,Instant.ofEpochSecond(proof.expiresAtEpochSecond())))throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
                long until=at.plusSeconds(ReviewListingSourceScope.MAX_SECONDS).getEpochSecond();
                if(current.grantDeadline()!=null)until=Math.min(until,current.grantDeadline().getEpochSecond());
                return ReviewListingSourceScope.Receipt.issue(target,ingress,original,proof,actor,company,org,store,
                        current.permissionRevision(),current.credentialEpoch(),until,keyId,key,clock.instant());
            });
        }
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
