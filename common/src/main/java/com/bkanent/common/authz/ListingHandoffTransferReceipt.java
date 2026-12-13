package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static com.bkanent.common.authz.AuthzContract.ALGORITHM;

/** Listing 的交接专用过户事实签名回执合同。只校验，不注册签发端或授予办理权限。 */
public record ListingHandoffTransferReceipt(Subject subject, String keyId, long issuedAt, long expiresAt,
                                           String signature) implements Serializable {
    static final String DOMAIN = "bkanent:listing:marketing-handoff-transfer-receipt:v1";
    private static final long MAX_SECONDS = 5;

    public ListingHandoffTransferReceipt {
        AuthzContract.require(subject != null && signature != null && expiresAt <= Instant.MAX.getEpochSecond());
        AuthzContract.signature(ALGORITHM, keyId, signature);
        AuthzContract.period(issuedAt, expiresAt, MAX_SECONDS);
    }

    /** 签名构造不授予权限；只允许可信 Listing 签发器在完成校验后调用。 */
    public static ListingHandoffTransferReceipt issue(Subject subject, String keyId, PrivateKey key,
            Instant now, long expiresAt) {
        long issued = now.getEpochSecond();
        AuthzContract.period(issued, expiresAt, MAX_SECONDS);
        byte[] message = payload(subject, keyId, issued, expiresAt);
        String signature = ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN, ALGORITHM, message, key));
        return new ListingHandoffTransferReceipt(subject, keyId, issued, expiresAt, signature);
    }

    /**
     * 预期项、期限和 Listing 公钥必须来自消费方本次已验的交接范围，不能取自回执或客户端。
     * 成功只证明完成事实漂移校验的一环。调用方仍须复查现行归档、用权及在岗。
     */
    public void verify(Subject expected, Instant liveScopeDeadline, Map<String, PublicKey> listingKeys, Instant now) {
        AuthzContract.check(expected != null && subject.equals(expected) && liveScopeDeadline != null
                        && Instant.ofEpochSecond(expiresAt).compareTo(liveScopeDeadline) <= 0,
                AuthzErrorCode.PERMISSION_DENIED);
        var key = listingKeys == null ? null : listingKeys.get(keyId);
        AuthzContract.check(key != null && ServiceIdentityCrypto.verify(DOMAIN, ALGORITHM,
                payload(subject, keyId, issuedAt, expiresAt), ServiceIdentityCrypto.decodeSignature(signature), key),
                AuthzErrorCode.PERMISSION_DENIED);
        // 生效前和截止时刻都拒绝；回执不得续长指定接任关系、当前归档或本次服务证明。
        if (now == null || now.getEpochSecond() < issuedAt || now.getEpochSecond() >= expiresAt) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
    }

    static byte[] payload(Subject s, String key, long issued, long expires) {
        return String.join("\n", key, Long.toString(issued), Long.toString(expires), s.requestNonce.toString(),
                s.assignment.toString(), Long.toString(s.assignmentVersion), Long.toString(s.dutyVersion),
                Long.toString(s.archiveVersion), s.archiveDigest,
                Long.toString(s.company), Long.toString(s.department), Long.toString(s.outgoing),
                Long.toString(s.receiver), s.draftId, Long.toString(s.draftRevision), s.draftDigest, s.decisionId,
                Long.toString(s.accountId), Long.toString(s.bindingVersion), Long.toString(s.listingId),
                Long.toString(s.listingVersion), s.transferBasis).getBytes(StandardCharsets.US_ASCII);
    }

    public record Subject(UUID requestNonce, UUID assignment, long assignmentVersion, long dutyVersion, long archiveVersion,
            String archiveDigest, long company,
            long department, long outgoing, long receiver, String draftId, long draftRevision, String draftDigest,
            String decisionId, long accountId, long bindingVersion, long listingId, long listingVersion,
            String transferBasis) implements Serializable {
        public Subject {
            // 固定来源为 Listing 本地已办结事实；只有摘要，不承载身份证、客户资料或过户附件。
            AuthzContract.require(requestNonce != null && assignment != null && assignmentVersion > 0 && dutyVersion > 0 && archiveVersion > 0
                    && company > 0 && department > 0 && outgoing > 0 && receiver > 0 && outgoing != receiver
                    && draftId != null && draftId.matches("mtd-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    && draftRevision > 0 && decisionId != null
                    && decisionId.matches("(?:mgd-)?[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    && accountId > 0 && bindingVersion > 0 && listingId > 0 && listingVersion >= 0
                    && transferBasis != null && transferBasis.matches("transfer-completion:[a-f0-9]{64}"));
            AuthzContract.hash(archiveDigest);
            AuthzContract.hash(draftDigest);
        }
        @Override public String toString() { return "ListingHandoffTransferSubject[受限]"; }
    }

    @Override public String toString() { return "ListingHandoffTransferReceipt[受限]"; }
}
