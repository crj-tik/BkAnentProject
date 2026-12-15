package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/** 双经纪退回重提日归属与请求时实际作业店为独立事实，历史店不是权限凭据。 */
public record ListingCollaborationResubmissionDayStoreReceipt(long actor, long company, long broker, String day, Target target,
        ListingRegistrationDayStoreReceipt.Store attributed, ListingRegistrationDayStoreReceipt.Store current, String requestHash, String proofHash, String keyId, long issuedAt, long expiresAt,
        String signature) implements Serializable {
    public static final String OPERATION = SigningRegistrationQualification.RESUBMIT_CORRECTION;
    private static final String DOMAIN = "bkanent:auth:listing-collaboration-resubmission-day-store:v1";
    private static final int MAX_SECONDS = 5;

    public ListingCollaborationResubmissionDayStoreReceipt {
        AuthzContract.require(actor > 0 && company > 0 && broker > 0 && target != null && attributed != null && current != null
                && day != null && day.matches("\\d{4}-\\d{2}-\\d{2}"));
        AuthzContract.hash(requestHash);
        AuthzContract.hash(proofHash);
        AuthzContract.signature(AuthzContract.ALGORITHM, keyId, signature);
        AuthzContract.period(issuedAt, expiresAt, MAX_SECONDS);
    }

    private static LocalDate businessDate(Instant at) { return ListingRegistrationDayStoreReceipt.businessDate(at); }

    private static Instant dayStart(LocalDate day) { return ListingRegistrationDayStoreReceipt.dayStart(day); }

    public static String callerHash(Target target, AuthzResponse authorization, RequestBinding original) {
        return hash(DOMAIN + "\n" + AuthzCanonicalHash.signedResponseHash(authorization) + "\n"
                + businessDate(Instant.ofEpochSecond(original.issuedAtEpochSecond())) + "\n" + target.canonical());
    }

    public static ListingCollaborationResubmissionDayStoreReceipt issue(Target target, AuthzResponse authorization, RequestBinding original,
            CallerProof proof, long actor, long company, long broker, LocalDate day, ListingRegistrationDayStoreReceipt.Store attributed,
            ListingRegistrationDayStoreReceipt.Store current,
            Instant now, long storeDeadline, String keyId, PrivateKey key) {
        long second = now.getEpochSecond();
        long until = Math.min(storeDeadline, Math.min(second + MAX_SECONDS, deadline(authorization, original, proof, day)));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String request = callerHash(target, authorization, original);
        var unsigned = new ListingCollaborationResubmissionDayStoreReceipt(actor, company, broker, day.toString(), target, attributed,
                current, request, hash(proof.signature()), keyId, second, until, null);
        unsigned.requireBound(authorization, original, proof, day);
        return new ListingCollaborationResubmissionDayStoreReceipt(actor, company, broker, day.toString(), target, attributed, current,
                request, unsigned.proofHash, keyId, second, until, ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN, AuthzContract.ALGORITHM, unsigned.payload(), key)));
    }

    public void verify(Target expected, AuthzResponse authorization, RequestBinding original, String credentialDigest, CallerProof proof,
            Map<String, PublicKey> keys, Instant now) {
        var key = keys.get(keyId);
        check(signature != null && key != null && ServiceIdentityCrypto.verify(DOMAIN, AuthzContract.ALGORITHM,
                payload(), ServiceIdentityCrypto.decodeSignature(signature), key));
        check(target.equals(expected));
        requireOriginal(expected, authorization, original, credentialDigest, now);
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
                && "auth-service".equals(proof.audience()) && proof.operation() == AuthzRpcOperation.CHECK_LISTING_COLLABORATION_RESUBMISSION_DAY_STORE
                && requestHash.equals(callerHash(target, authorization, original)) && requestHash.equals(proof.requestHash())
                && proofHash.equals(hash(proof.signature())) && issuedAt >= proof.issuedAtEpochSecond()
                && expiresAt <= deadline(authorization, original, proof, expectedDay)
                && day.equals(expectedDay.toString())
                && expectedDay.equals(businessDate(Instant.ofEpochSecond(original.issuedAtEpochSecond())))
                && expectedDay.equals(businessDate(Instant.ofEpochSecond(issuedAt)))
                && Long.toString(actor).equals(context.actorId())
                && Long.valueOf(company).equals(identities.get(AuthzContract.COMPANY_IDENTITY))
                && Long.valueOf(broker).equals(identities.get("BROKER"))
                && permits(authorization));
    }

    private static long deadline(AuthzResponse authorization, RequestBinding original, CallerProof proof, LocalDate day) {
        return Math.min(dayStart(day.plusDays(1)).getEpochSecond(), Math.min(original.expiresAtEpochSecond(),
                Math.min(proof.expiresAtEpochSecond(), AuthzDeadlines.effectiveDeadline(
                authorization.context(), authorization.snapshot(), authorization.freshness()))));
    }

    private byte[] payload() {
        return String.join("\n", keyId, requestHash, proofHash, Long.toString(issuedAt), Long.toString(expiresAt),
                Long.toString(actor), Long.toString(company), Long.toString(broker), day,
                target.canonical(), store(attributed), store(current)).getBytes(StandardCharsets.US_ASCII);
    }

    private static String hash(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    private static void check(boolean accepted) { AuthzContract.check(accepted, AuthzErrorCode.PERMISSION_DENIED); }

    private static String store(ListingRegistrationDayStoreReceipt.Store value) {
        return value.membership() + ":" + value.organization() + ":" + value.business() + ":" + value.mappingVersion();
    }

    public static boolean permits(AuthzResponse authorization) {
        var operations = authorization.context().allowedOperations();
        var permissions = authorization.snapshot().permissions();
        return SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS.stream()
                .allMatch(operation -> AuthzOperationPolicy.allows(operation, operations, permissions));
    }

    public static void requireOriginal(Target target, AuthzResponse authorization, RequestBinding original,
            String credentialDigest, Instant now) {
        var context = authorization.context();
        var path = "/listings/" + target.listing() + "/signing/registrations/" + target.signing() + "/collaboration-corrections/" + target.proposal() + "/resubmit";
        // 仅由原经办按现有效独立退回重提的双经纪命令；请求正文仍由已验原 Gateway 摘要绑定，不把客户内容转交 Auth。
        check(original != null && "gateway".equals(original.callerService())
                && ListingRegistrationStoreReceipt.CALLER.equals(original.audience())
                && original.audience().equals(context.audience()) && "POST".equals(original.method())
                && path.equals(original.originalPath()) && path.equals(original.targetPath()) && original.query().isEmpty()
                && original.runId() == null && original.sessionId() == null
                && context.runId() == null && context.sessionId() == null
                && original.requestId().equals(context.requestId()) && original.nonce().equals(context.nonce())
                && original.policyDigest().equals(context.policyDigest())
                && context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest, original))
                && now.getEpochSecond() < original.expiresAtEpochSecond() && permits(authorization));
    }

    public record Target(long listing, long version, UUID signing, UUID hold, UUID event, long revision,
                         UUID collaboration, UUID proposal, long proposalVersion, String proposalDigest,
                         UUID returnId, long returnRevision, String returnDigest,
                         long priorRevision, long priorListingVersion, String priorDigest,
                         String revisionDigest, String partyProofDigest) implements Serializable {
        public Target {
            AuthzContract.require(listing > 0 && version >= 0 && signing != null && hold != null && event != null
                    && collaboration != null && proposal != null && proposalVersion > 0 && returnId != null && !returnId.equals(event) && returnRevision > 1 && returnRevision < Long.MAX_VALUE
                    && revision == returnRevision + 1 && priorRevision == returnRevision - 1 && priorListingVersion >= 0);
            AuthzContract.hash(returnDigest);
            AuthzContract.hash(proposalDigest);
            AuthzContract.hash(priorDigest);
            AuthzContract.hash(revisionDigest);
            AuthzContract.hash(partyProofDigest);
        }
        private String canonical() {
            return "COLLAB_RESUBMIT:" + listing + ":" + version + ":" + signing + ":" + hold + ":" + event + ":" + revision
                    + ":" + collaboration + ":" + proposal + ":" + proposalVersion + ":" + proposalDigest
                    + ":" + returnId + ":" + returnRevision + ":" + returnDigest + ":" + priorRevision + ":" + priorListingVersion
                    + ":" + priorDigest + ":" + revisionDigest + ":" + partyProofDigest;
        }
    }

    @Override public String toString() { return "ListingCollaborationResubmissionDayStoreReceipt[受限]"; }
}
