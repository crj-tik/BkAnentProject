package com.bkanent.common.memory;
import com.bkanent.common.authz.*;
import java.io.Serializable;
import java.util.List;
import java.time.Instant;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Map;

/** 狭义客户历史真源，只返回版本化业务引用。调用服务与当前用户上下文分别签名。 */
public interface CustomerHistorySources {
    record Query(long customerId,String previousRunId,String runtimeRef,String recordId,long selectedDemandVersion,
                 AuthorizationContext authorization,AuthzFreshness freshness) implements Serializable {}
    record Check(MemorySourceRef source,AuthorizationContext authorization,AuthzFreshness freshness) implements Serializable {}
    List<MemorySourceRef> resolve(Query query,CallerProof signed);
    boolean current(Check check,CallerProof signed);
    static String digest(Query q){return MemoryCanonicalHash.contentHash(List.of("customer-history-resolve",q.customerId(),q.previousRunId(),q.runtimeRef(),q.recordId(),q.selectedDemandVersion(),
            AuthzCanonicalHash.signedContextHash(q.authorization()),AuthzCanonicalHash.signedFreshnessHash(q.freshness())));}
    static String digest(Check q){return MemoryCanonicalHash.contentHash(List.of("customer-history-recheck",q.source(),
            AuthzCanonicalHash.signedContextHash(q.authorization()),AuthzCanonicalHash.signedFreshnessHash(q.freshness())));}
    static CallerProof sign(String caller,String hash,String keyId,PrivateKey key){
        long now=Instant.now().getEpochSecond();String id=java.util.UUID.randomUUID().toString();
        String nonce=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new java.security.SecureRandom().generateSeed(32));
        return AuthzSignature.sign(new CallerProof(caller,"customer-service",AuthzRpcOperation.CHECK_CUSTOMER_MEMORY_SOURCE,id,hash,nonce,now,now+10,"Ed25519",keyId,null),key);
    }
    static void verify(CallerProof proof,String caller,String hash,Map<String,PublicKey> keys){
        AuthzSignature.verifyCallerProof(proof,caller,"customer-service",AuthzRpcOperation.CHECK_CUSTOMER_MEMORY_SOURCE,
                proof.requestId(),hash,proof.nonce(),java.util.Set.of(AuthzRpcOperation.CHECK_CUSTOMER_MEMORY_SOURCE),keys,Instant.now());
    }
}
