package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

/** 单独的 Customer 作业门店签发，不接受 Listing 通用权限或历史店代当前。 */
public final class CustomerInquiryStoreAdmission {
    private final AuthorizationRepository repository;
    private final Map<String,PublicKey> authorizationKeys;
    private final Map<String,PublicKey> callerKeys;
    private final Set<AuthzRpcOperation> acl;
    private final Clock clock;

    public CustomerInquiryStoreAdmission(AuthorizationRepository repository,Map<String,PublicKey> authorizationKeys,
            Map<String,PublicKey> callerKeys,Set<AuthzRpcOperation> acl,Clock clock) {
        this.repository=java.util.Objects.requireNonNull(repository);
        this.authorizationKeys=Map.copyOf(authorizationKeys);
        this.callerKeys=Map.copyOf(callerKeys);
        this.acl=Set.copyOf(acl);
        this.clock=java.util.Objects.requireNonNull(clock);
    }

    public CustomerInquiryDayStoreReceipt checkAndIssueInquiry(CustomerInquiryDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CustomerInquiryDayStoreReceipt.CALLER, "auth-service", AuthzRpcOperation.CHECK_CUSTOMER_INQUIRY_DAY_STORE,
                proof.requestId(), CustomerInquiryDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                acl, callerKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CustomerInquiryDayStoreReceipt.CALLER, authorizationKeys, now)) {
            CustomerInquiryDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(CustomerInquiryDayStoreReceipt.OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CustomerInquiryDayStoreReceipt.CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(CustomerInquiryStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().contains(CustomerInquiryDayStoreReceipt.OPERATION)
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (!Long.valueOf(result.current().business()).equals(activeStore)
                        || !Long.valueOf(result.current().organization()).equals(current.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))) throw denied();
                return CustomerInquiryDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
