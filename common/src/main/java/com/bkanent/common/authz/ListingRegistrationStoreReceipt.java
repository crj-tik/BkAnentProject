package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;

/** Auth 证明本次挂牌唯一作业门店，不授予挂牌、交接或门店查看权限。 */
public record ListingRegistrationStoreReceipt(long actor, long company, long broker, long storeOrg,
        long storeBusiness, String requestHash, String proofHash, String keyId, long issuedAt, long expiresAt,
        String signature) implements Serializable {
    public static final String CALLER = "listing-master-service";
    public static final String PATH = "/listings";
    public static final String OPERATION = "listing.create";
    private static final String DOMAIN = "bkanent:auth:listing-registration-store:v1";
    private static final int MAX_SECONDS = 5;

    public ListingRegistrationStoreReceipt {
        AuthzContract.require(actor > 0 && company > 0 && broker > 0 && storeOrg > 0 && storeBusiness > 0);
        AuthzContract.hash(requestHash);
        AuthzContract.hash(proofHash);
        AuthzContract.signature(AuthzContract.ALGORITHM, keyId, signature);
        AuthzContract.period(issuedAt, expiresAt, MAX_SECONDS);
    }

    public static String callerHash(AuthzResponse authorization) {
        return hash(DOMAIN + "\n" + AuthzCanonicalHash.signedResponseHash(authorization));
    }

    public static void requireOriginal(AuthzResponse authorization, RequestBinding original,
            String credentialDigest, Instant now) {
        var context = authorization.context();
        // 仅原 Gateway 的挂牌命令，签名解析摘要已经绑定原请求体、路径、请求号和 nonce。
        check(original != null && "gateway".equals(original.callerService()) && CALLER.equals(original.audience())
                && CALLER.equals(context.audience()) && "POST".equals(original.method())
                && PATH.equals(original.originalPath()) && PATH.equals(original.targetPath()) && original.query().isEmpty()
                && original.runId() == null && original.sessionId() == null
                && context.runId() == null && context.sessionId() == null
                && original.requestId().equals(context.requestId()) && original.nonce().equals(context.nonce())
                && original.policyDigest().equals(context.policyDigest())
                && context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest, original))
                && now.getEpochSecond() < original.expiresAtEpochSecond());
    }

    public static ListingRegistrationStoreReceipt issue(AuthzResponse authorization, CallerProof proof,
            long actor, long company, long broker, long storeOrg, long storeBusiness, Instant now, long membershipDeadline,
            String keyId, PrivateKey key) {
        long second = now.getEpochSecond();
        long until = Math.min(membershipDeadline, Math.min(second + MAX_SECONDS, deadline(authorization, proof)));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String request = callerHash(authorization);
        var unsigned = new ListingRegistrationStoreReceipt(actor, company, broker, storeOrg, storeBusiness,
                request, hash(proof.signature()), keyId, second, until, null);
        unsigned.requireBound(authorization, proof);
        return new ListingRegistrationStoreReceipt(actor, company, broker, storeOrg, storeBusiness, request,
                unsigned.proofHash, keyId, second, until, ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN, AuthzContract.ALGORITHM, unsigned.payload(), key)));
    }

    public void verify(AuthzResponse authorization, CallerProof proof, Map<String, PublicKey> keys, Instant now) {
        var key = keys.get(keyId);
        check(signature != null && key != null && ServiceIdentityCrypto.verify(DOMAIN, AuthzContract.ALGORITHM,
                payload(), ServiceIdentityCrypto.decodeSignature(signature), key));
        requireBound(authorization, proof);
        if (now.getEpochSecond() < issuedAt || now.getEpochSecond() >= expiresAt) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
    }

    private void requireBound(AuthzResponse authorization, CallerProof proof) {
        var context = authorization.context();
        var identities = context.businessIdentities();
        // 即使 Auth 签名有效，也不能用于其他经办、原请求或另一轮票据请求。
        check(CALLER.equals(context.audience()) && CALLER.equals(proof.callerService())
                && proof.operation() == AuthzRpcOperation.CHECK_LISTING_REGISTRATION_STORE
                && "auth-service".equals(proof.audience()) && requestHash.equals(callerHash(authorization))
                && requestHash.equals(proof.requestHash()) && proofHash.equals(hash(proof.signature()))
                && issuedAt >= proof.issuedAtEpochSecond() && expiresAt <= deadline(authorization, proof)
                && Long.toString(actor).equals(context.actorId())
                && Long.valueOf(company).equals(identities.get(AuthzContract.COMPANY_IDENTITY))
                && Long.valueOf(broker).equals(identities.get("BROKER"))
                && AuthzOperationPolicy.allows(OPERATION, context.allowedOperations(), authorization.snapshot().permissions()));
    }

    private static long deadline(AuthzResponse authorization, CallerProof proof) {
        return Math.min(proof.expiresAtEpochSecond(), AuthzDeadlines.effectiveDeadline(
                authorization.context(), authorization.snapshot(), authorization.freshness()));
    }

    private byte[] payload() {
        return String.join("\n", keyId, requestHash, proofHash, Long.toString(issuedAt), Long.toString(expiresAt),
                Long.toString(actor), Long.toString(company), Long.toString(broker), Long.toString(storeOrg),
                Long.toString(storeBusiness)).getBytes(StandardCharsets.US_ASCII);
    }

    private static String hash(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    private static void check(boolean accepted) { AuthzContract.check(accepted, AuthzErrorCode.PERMISSION_DENIED); }
    @Override public String toString() { return "ListingRegistrationStoreReceipt[受限]"; }
}
