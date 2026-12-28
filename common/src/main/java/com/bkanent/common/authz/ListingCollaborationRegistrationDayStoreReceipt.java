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

/** 正式协作登记双方各自登记日归属与实时作业店为独立事实，历史店不是权限凭据。 */
public record ListingCollaborationRegistrationDayStoreReceipt(long actor, long company, long broker, String day, Target target,
        ListingRegistrationDayStoreReceipt.Store attributed, ListingRegistrationDayStoreReceipt.Store current, String requestHash, String proofHash, String keyId, long issuedAt, long expiresAt,
        String signature, ListingRegistrationDayStoreReceipt.Store buyerAttributed, ListingRegistrationDayStoreReceipt.Store buyerCurrent) implements Serializable {
    public static final String OPERATION = SigningRegistrationQualification.REGISTER;
    public static final java.util.List<String> REQUIRED_OPERATIONS = java.util.stream.Stream.concat(
            SigningRegistrationQualification.SELLER_OPERATIONS.stream(), java.util.stream.Stream.of(OPERATION)).toList();
    private static final String DOMAIN = "bkanent:auth:listing-collaboration-registration-day-store:v1";
    private static final int MAX_SECONDS = 5;

    // 旧版卖方专用回执保留原字段/原签名序列，不得用于新版双侧目标。
    public ListingCollaborationRegistrationDayStoreReceipt(long actor,long company,long broker,String day,Target target,
            ListingRegistrationDayStoreReceipt.Store attributed,ListingRegistrationDayStoreReceipt.Store current,String requestHash,
            String proofHash,String keyId,long issuedAt,long expiresAt,String signature) {
        this(actor,company,broker,day,target,attributed,current,requestHash,proofHash,keyId,issuedAt,expiresAt,signature,null,null);
    }

    public ListingCollaborationRegistrationDayStoreReceipt {
        AuthzContract.require(actor > 0 && company > 0 && broker > 0 && target != null && attributed != null && current != null
                && day != null && day.matches("\\d{4}-\\d{2}-\\d{2}"));
        AuthzContract.require(target.hasBuyer() ? buyerAttributed!=null && buyerCurrent!=null
                && target.buyerActor()!=actor && target.buyerBroker()!=broker : buyerAttributed==null && buyerCurrent==null);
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

    public static ListingCollaborationRegistrationDayStoreReceipt issue(Target target, AuthzResponse authorization, RequestBinding original,
            CallerProof proof, long actor, long company, long broker, LocalDate day, ListingRegistrationDayStoreReceipt.Store attributed,
            ListingRegistrationDayStoreReceipt.Store current,
            Instant now, long storeDeadline, String keyId, PrivateKey key) {
        return issue(target,authorization,original,proof,actor,company,broker,day,attributed,current,null,null,now,storeDeadline,keyId,key);
    }

    public static ListingCollaborationRegistrationDayStoreReceipt issue(Target target, AuthzResponse authorization, RequestBinding original,
            CallerProof proof, long actor, long company, long broker, LocalDate day, ListingRegistrationDayStoreReceipt.Store attributed,
            ListingRegistrationDayStoreReceipt.Store current, ListingRegistrationDayStoreReceipt.Store buyerAttributed,
            ListingRegistrationDayStoreReceipt.Store buyerCurrent,
            Instant now, long storeDeadline, String keyId, PrivateKey key) {
        long second = now.getEpochSecond();
        long until = Math.min(storeDeadline, Math.min(second + MAX_SECONDS, deadline(authorization, original, proof, day)));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        String request = callerHash(target, authorization, original);
        var unsigned = new ListingCollaborationRegistrationDayStoreReceipt(actor, company, broker, day.toString(), target, attributed,
                current, request, hash(proof.signature()), keyId, second, until, null,buyerAttributed,buyerCurrent);
        unsigned.requireBound(authorization, original, proof, day);
        return new ListingCollaborationRegistrationDayStoreReceipt(actor, company, broker, day.toString(), target, attributed, current,
                request, unsigned.proofHash, keyId, second, until, ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN, AuthzContract.ALGORITHM, unsigned.payload(), key)),buyerAttributed,buyerCurrent);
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
                && "auth-service".equals(proof.audience()) && proof.operation() == AuthzRpcOperation.CHECK_LISTING_COLLABORATION_REGISTRATION_DAY_STORE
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
        String base=String.join("\n", keyId, requestHash, proofHash, Long.toString(issuedAt), Long.toString(expiresAt),
                Long.toString(actor), Long.toString(company), Long.toString(broker), day,
                target.canonical(), store(attributed), store(current));
        // 明确区分原卖方签名语义与新双侧签名，买方日店也在同一不可拆分回执内。
        return (target.hasBuyer()?base+"\nBUYER_STORES\n"+store(buyerAttributed)+"\n"+store(buyerCurrent):base)
                .getBytes(StandardCharsets.US_ASCII);
    }

    private static String hash(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    private static void check(boolean accepted) { AuthzContract.check(accepted, AuthzErrorCode.PERMISSION_DENIED); }

    private static String store(ListingRegistrationDayStoreReceipt.Store value) {
        return value.membership() + ":" + value.organization() + ":" + value.business() + ":" + value.mappingVersion();
    }

    public static boolean permits(AuthzResponse authorization) {
        var operations = authorization.context().allowedOperations();
        var permissions = authorization.snapshot().permissions();
        return REQUIRED_OPERATIONS.stream()
                .allMatch(operation -> AuthzOperationPolicy.allows(operation, operations, permissions));
    }

    public static void requireOriginal(Target target, AuthzResponse authorization, RequestBinding original,
            String credentialDigest, Instant now) {
        var context = authorization.context();
        var path = "/listings/" + target.listing() + "/signing/collaborations/" + target.collaboration() + "/registration";
        // 仅卖方原经办从双边同版协作提交的正式登记命令；请求正文仍由已验原 Gateway 摘要绑定，不把客户内容转交 Auth。
        check(original != null && "gateway".equals(original.callerService())
                && ListingRegistrationStoreReceipt.CALLER.equals(original.audience())
                && original.audience().equals(context.audience()) && "POST".equals(original.method())
                && path.equals(original.originalPath()) && path.equals(original.targetPath()) && original.query().isEmpty()
                && original.runId() == null && original.sessionId() == null
                && context.runId() == null && context.sessionId() == null
                && original.requestId().equals(context.requestId()) && original.nonce().equals(context.nonce())
                && original.policyDigest().equals(context.policyDigest())
                && context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest, original))
                && now.getEpochSecond() < original.expiresAtEpochSecond() && permits(authorization)
                && (!target.hasBuyer() || (!Long.toString(target.buyerActor()).equals(context.actorId())
                    && !target.buyerBroker().equals(context.businessIdentities().get("BROKER")))));
    }

    public record Target(long listing, long version, UUID collaboration, long collaborationVersion, UUID draft, UUID signing, UUID hold,
                         String invitationDigest, String declarationsDigest, String partyProofDigest, Long buyerActor, Long buyerBroker) implements Serializable {
        public Target(long listing,long version,UUID collaboration,long collaborationVersion,UUID draft,UUID signing,UUID hold,
                      String invitationDigest,String declarationsDigest,String partyProofDigest) {
            this(listing,version,collaboration,collaborationVersion,draft,signing,hold,invitationDigest,declarationsDigest,partyProofDigest,null,null);
        }
        public Target {
            AuthzContract.require(listing > 0 && version >= 0 && collaboration != null && collaborationVersion > 0
                    && draft != null && signing != null && hold != null);
            AuthzContract.hash(invitationDigest);
            AuthzContract.hash(declarationsDigest);
            AuthzContract.hash(partyProofDigest);
            AuthzContract.require((buyerActor==null && buyerBroker==null)
                    || (buyerActor!=null && buyerBroker!=null && buyerActor>0 && buyerBroker>0));
        }
        public boolean hasBuyer(){return buyerActor!=null;}
        private String canonical() {
            return "DUAL_REGISTER:" + listing + ":" + version + ":" + collaboration + ":" + collaborationVersion + ":" + draft + ":" + signing + ":" + hold + ":"
                    + invitationDigest + ":" + declarationsDigest + ":" + partyProofDigest
                    + (hasBuyer()?":BUYER:"+buyerActor+":"+buyerBroker:"");
        }
    }

    @Override public String toString() { return "ListingCollaborationRegistrationDayStoreReceipt[受限]"; }
}
