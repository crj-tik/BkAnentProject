package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/** 只核佣金异议当前经办店，不引入历史业绩店授权。经办关系由已验 Listing 同笔业务提供。 */
public final class ListingCommissionReviewStoreAdmission {
    private final AuthorizationRepository repository;
    private final Map<String,PublicKey> authorityKeys,listingKeys;
    private final Clock clock;

    public ListingCommissionReviewStoreAdmission(AuthorizationRepository repository,Map<String,PublicKey> authorityKeys,
            Map<String,PublicKey> listingKeys,Clock clock) {
        this.repository=repository;this.authorityKeys=Map.copyOf(authorityKeys);this.listingKeys=Map.copyOf(listingKeys);this.clock=clock;
    }

    public ListingCommissionReviewStoreReceipt verify(ListingCommissionReviewStoreReceipt.Target target,RequestBinding original,
            String credentialDigest,AuthzResponse ingress,CallerProof proof,String keyId,PrivateKey key) {
        if(target==null||original==null||credentialDigest==null||ingress==null||proof==null)throw denied();
        var now=clock.instant();
        var op=ListingCommissionReviewStoreReceipt.RPC;
        AuthzSignature.verifyCallerProof(proof,ListingCommissionReviewStoreReceipt.CALLER,"auth-service",op,proof.requestId(),
                ListingCommissionReviewStoreReceipt.callerHash(target,ingress,original),proof.nonce(),Set.of(op),listingKeys,now);
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(ingress,ListingCommissionReviewStoreReceipt.CALLER,authorityKeys,now)) {
            ListingCommissionReviewStoreReceipt.requireOriginal(target,ingress,original,credentialDigest,now);
            AuthzRequestScope.requireOperation(ListingCommissionReviewStoreReceipt.OPERATION);
            var c=ingress.context();
            long manager=AuthzRequestScope.actorId();
            if(manager==target.handlerActor()||proof.requestId().equals(original.requestId())||proof.nonce().equals(original.nonce())
                    ||proof.issuedAtEpochSecond()<c.issuedAtEpochSecond()
                    ||proof.expiresAtEpochSecond()>Math.min(original.expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(c,ingress.snapshot(),ingress.freshness())))throw denied();
            if(!repository.consumeNonce(ListingCommissionReviewStoreReceipt.CALLER,proof.keyId(),
                    AuthzCanonicalHash.bodyHash(proof.nonce().getBytes(StandardCharsets.US_ASCII)),now,Instant.ofEpochSecond(proof.expiresAtEpochSecond())))
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            return repository.withWriterLock(()->{
                var observed=clock.instant();
                if(!repository.roleOnlyMode())throw denied();
                var operator=repository.snapshot(manager,observed).orElseThrow(ListingCommissionReviewStoreAdmission::denied);
                var handler=repository.snapshot(target.handlerActor(),observed).orElseThrow(ListingCommissionReviewStoreAdmission::denied);
                long company=target.company();
                Long storeOrg=operator.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY);
                Long storeBusiness=operator.businessIdentities().get("STORE");
                // 显式专权与当下实际唯一门店共同作用；岗位名、旧店、管理员标记、不完整组织关系均不能替代。
                if(!"ACTIVE".equals(operator.status())||!"ACTIVE".equals(handler.status())
                        ||operator.permissionRevision()!=c.permissionRevision()||operator.credentialEpoch()!=c.credentialEpoch()
                        ||!operator.permissions().contains(ListingCommissionReviewStoreReceipt.OPERATION)
                        ||!Long.valueOf(company).equals(operator.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        ||!Long.valueOf(company).equals(handler.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        ||!Long.valueOf(target.handlerBroker()).equals(handler.businessIdentities().get("BROKER"))
                        ||storeOrg==null||storeOrg<=0||storeBusiness==null||storeBusiness<=0
                        ||!storeOrg.equals(c.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                        ||!storeBusiness.equals(c.businessIdentities().get("STORE"))
                        ||!storeOrg.equals(handler.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                        ||!storeBusiness.equals(handler.businessIdentities().get("STORE"))
                        ||!repository.hasUniqueCurrentStore(manager,company,storeOrg,observed)
                        ||!repository.hasUniqueCurrentStore(target.handlerActor(),company,storeOrg,observed))throw denied();
                long until=observed.plusSeconds(5).getEpochSecond();
                if(operator.grantDeadline()!=null)until=Math.min(until,operator.grantDeadline().getEpochSecond());
                if(handler.grantDeadline()!=null)until=Math.min(until,handler.grantDeadline().getEpochSecond());
                return ListingCommissionReviewStoreReceipt.issue(target,ingress,original,proof,manager,company,storeOrg,storeBusiness,
                        clock.instant(),until,keyId,key);
            });
        }
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
