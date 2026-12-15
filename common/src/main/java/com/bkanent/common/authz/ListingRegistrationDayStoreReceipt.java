package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

/** 原挂牌归属与请求时实际作业店为独立事实，历史店不是权限凭据。 */
public record ListingRegistrationDayStoreReceipt(long actor, long company, long broker, String day,
        Store attributed, Store current, String requestHash, String proofHash, String keyId, long issuedAt, long expiresAt,
        String signature) implements Serializable {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String DOMAIN = "bkanent:auth:listing-registration-day-store:v1";
    private static final int MAX_SECONDS = 5;

    public ListingRegistrationDayStoreReceipt {
        AuthzContract.require(actor > 0 && company > 0 && broker > 0 && attributed != null && current != null
                && day != null && day.matches("\\d{4}-\\d{2}-\\d{2}"));
        AuthzContract.hash(requestHash);
        AuthzContract.hash(proofHash);
        AuthzContract.signature(AuthzContract.ALGORITHM, keyId, signature);
        AuthzContract.period(issuedAt, expiresAt, MAX_SECONDS);
    }

    public static LocalDate businessDate(Instant at) { return at.atZone(BUSINESS_ZONE).toLocalDate(); }

    public static Instant dayStart(LocalDate day) { return day.atStartOfDay(BUSINESS_ZONE).toInstant(); }

    public static String callerHash(AuthzResponse authorization, RequestBinding original) {
        return hash(DOMAIN + "\n" + AuthzCanonicalHash.signedResponseHash(authorization) + "\n"
                + businessDate(Instant.ofEpochSecond(original.issuedAtEpochSecond())));
    }

    public static ListingRegistrationDayStoreReceipt issue(AuthzResponse authorization, RequestBinding original,
            CallerProof proof, long actor, long company, long broker, LocalDate day, Store attributed, Store current,
            Instant now, long storeDeadline, String keyId, PrivateKey key) {
        long second = now.getEpochSecond();
        long until = Math.min(storeDeadline, Math.min(second + MAX_SECONDS, deadline(authorization, original, proof, day)));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String request = callerHash(authorization, original);
        var unsigned = new ListingRegistrationDayStoreReceipt(actor, company, broker, day.toString(), attributed,
                current, request, hash(proof.signature()), keyId, second, until, null);
        unsigned.requireBound(authorization, original, proof, day);
        return new ListingRegistrationDayStoreReceipt(actor, company, broker, day.toString(), attributed, current,
                request, unsigned.proofHash, keyId, second, until, ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN, AuthzContract.ALGORITHM, unsigned.payload(), key)));
    }

    public void verify(AuthzResponse authorization, RequestBinding original, String credentialDigest, CallerProof proof,
            Map<String, PublicKey> keys, Instant now) {
        var key = keys.get(keyId);
        check(signature != null && key != null && ServiceIdentityCrypto.verify(DOMAIN, AuthzContract.ALGORITHM,
                payload(), ServiceIdentityCrypto.decodeSignature(signature), key));
        ListingRegistrationStoreReceipt.requireOriginal(authorization, original, credentialDigest, now);
        requireBound(authorization, original, proof, businessDate(Instant.ofEpochSecond(original.issuedAtEpochSecond())));
        if (now.getEpochSecond() < issuedAt || now.getEpochSecond() >= expiresAt || !day.equals(businessDate(now).toString())) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
    }

    private void requireBound(AuthzResponse authorization, RequestBinding original, CallerProof proof, LocalDate expectedDay) {
        var context = authorization.context();
        var identities = context.businessIdentities();
        String service = ListingRegistrationStoreReceipt.CALLER;
        check(service.equals(context.audience()) && service.equals(proof.callerService())
                && "auth-service".equals(proof.audience()) && proof.operation() == AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE
                && requestHash.equals(callerHash(authorization, original)) && requestHash.equals(proof.requestHash())
                && proofHash.equals(hash(proof.signature())) && issuedAt >= proof.issuedAtEpochSecond()
                && expiresAt <= deadline(authorization, original, proof, expectedDay)
                && day.equals(expectedDay.toString())
                && expectedDay.equals(businessDate(Instant.ofEpochSecond(original.issuedAtEpochSecond())))
                && expectedDay.equals(businessDate(Instant.ofEpochSecond(issuedAt)))
                && Long.toString(actor).equals(context.actorId())
                && Long.valueOf(company).equals(identities.get(AuthzContract.COMPANY_IDENTITY))
                && Long.valueOf(broker).equals(identities.get("BROKER"))
                && AuthzOperationPolicy.allows(ListingRegistrationStoreReceipt.OPERATION,
                    context.allowedOperations(), authorization.snapshot().permissions()));
    }

    private static long deadline(AuthzResponse authorization, RequestBinding original, CallerProof proof, LocalDate day) {
        return Math.min(dayStart(day.plusDays(1)).getEpochSecond(), Math.min(original.expiresAtEpochSecond(),
                Math.min(proof.expiresAtEpochSecond(), AuthzDeadlines.effectiveDeadline(
                authorization.context(), authorization.snapshot(), authorization.freshness()))));
    }

    private byte[] payload() {
        return String.join("\n", keyId, requestHash, proofHash, Long.toString(issuedAt), Long.toString(expiresAt),
                Long.toString(actor), Long.toString(company), Long.toString(broker), day,
                attributed.canonical(), current.canonical()).getBytes(StandardCharsets.US_ASCII);
    }

    private static String hash(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    private static void check(boolean accepted) { AuthzContract.check(accepted, AuthzErrorCode.PERMISSION_DENIED); }

    public record Store(long membership, long organization, long business, long mappingVersion) implements Serializable {
        public Store { AuthzContract.require(membership > 0 && organization > 0 && business > 0 && mappingVersion > 0); }

        private String canonical() { return membership + ":" + organization + ":" + business + ":" + mappingVersion; }
        @Override public String toString() { return "Store[受限]"; }
    }

    @Override public String toString() { return "ListingRegistrationDayStoreReceipt[受限]"; }
}
