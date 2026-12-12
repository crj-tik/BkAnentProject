package com.bkanent.common.authz;

import static com.bkanent.common.authz.AuthzContract.ALGORITHM;
import static com.bkanent.common.security.ServiceIdentityCrypto.decodeSignature;
import static com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;

/** Auth 对一次窄查询签发的短时人员事实，不表示在岗，也不授予交接办理权。 */
public record MarketingHandoffIdentityReceipt(String requestHash, String callerProofHash,
        String keyId, long issuedAt, long expiresAt, Identity outgoing, Identity receiver, String signature) implements Serializable {
    private static final String DOMAIN = "bkanent:auth:marketing-handoff-identity-receipt:v1";
    private static final long MAX_SECONDS = 5;

    public MarketingHandoffIdentityReceipt {
        AuthzContract.hash(requestHash);
        AuthzContract.hash(callerProofHash);
        AuthzContract.signature(ALGORITHM, keyId, signature);
        AuthzContract.period(issuedAt, expiresAt, MAX_SECONDS);
        AuthzContract.require(receiver != null);
    }

    public static MarketingHandoffIdentityReceipt issue(MarketingHandoffIdentityCommand command,
            AuthzResponse ingress, CallerProof proof, Identity outgoing, Identity receiver,
            String keyId, PrivateKey key, Instant now) {
        long issued = now.getEpochSecond();
        // 回执只对本次服务证明有效，期限不能超过原命令和服务证明的截止。
        long expires = Math.min(issued + MAX_SECONDS, parentDeadline(ingress, proof));
        if (issued >= expires) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var unsigned = new MarketingHandoffIdentityReceipt(command.callerRequestHash(ingress), proofHash(proof),
                keyId, issued, expires, outgoing, receiver, null);
        unsigned.requireSubjects(command, ingress);
        return new MarketingHandoffIdentityReceipt(unsigned.requestHash, unsigned.callerProofHash, keyId, issued,
                expires, outgoing, receiver, encodeSignature(ServiceIdentityCrypto.sign(DOMAIN, ALGORITHM,
                unsigned.payload(), key)));
    }

    public void verify(MarketingHandoffIdentityCommand command, AuthzResponse ingress, CallerProof proof,
                       Map<String, PublicKey> authReceiptKeys, Instant now) {
        var key = authReceiptKeys.get(keyId);
        check(signature != null && key != null && ServiceIdentityCrypto.verify(DOMAIN, ALGORITHM,
                payload(), decodeSignature(signature), key));
        String expectedHash = command.callerRequestHash(ingress);
        // 即使是 Auth 的合法签名，也不能把另一条命令或另一轮查询的回执用于当前写入。
        check(expectedHash.equals(requestHash) && expectedHash.equals(proof.requestHash())
                && proofHash(proof).equals(callerProofHash) && issuedAt >= proof.issuedAtEpochSecond()
                && expiresAt <= parentDeadline(ingress, proof));
        long second = now.getEpochSecond();
        if (second < issuedAt || second >= expiresAt) throw new AuthzException(AuthzErrorCode.EXPIRED);
        requireSubjects(command, ingress);
    }

    private void requireSubjects(MarketingHandoffIdentityCommand command, AuthzResponse ingress) {
        Long company = ingress.context().businessIdentities().get(AuthzContract.COMPANY_IDENTITY);
        check(company != null && receiver.company == company && receiver.user == command.receiver()
                && receiver.accountActive && !ingress.context().actorId().equals(Long.toString(receiver.user)));
        if (command.action() == MarketingHandoffIdentityCommand.Action.ASSIGN) {
            check(outgoing != null && outgoing.user == command.outgoing() && outgoing.company == company
                    && outgoing.broker != receiver.broker);
        } else {
            check(outgoing == null);
        }
    }

    private static long parentDeadline(AuthzResponse ingress, CallerProof proof) {
        return Math.min(proof.expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(ingress.context(), ingress.snapshot(), ingress.freshness()));
    }

    private static String proofHash(CallerProof proof) {
        check(proof.signature() != null);
        // 服务签名已经覆盖全部定序字段；使用其规范编码摘要绑定确切的带签名请求。
        return AuthzCanonicalHash.bodyHash(proof.signature().getBytes(StandardCharsets.US_ASCII));
    }

    private byte[] payload() {
        String subject = outgoing == null ? "-" : outgoing.canonical();
        return String.join("\n", keyId, requestHash, callerProofHash, Long.toString(issuedAt),
                Long.toString(expiresAt), subject, receiver.canonical()).getBytes(StandardCharsets.US_ASCII);
    }

    private static void check(boolean allowed) {
        AuthzContract.check(allowed, AuthzErrorCode.PERMISSION_DENIED);
    }

    public record Identity(long user, long company, long broker, boolean accountActive) implements Serializable {
        public Identity {
            AuthzContract.require(user > 0 && company > 0 && broker > 0);
        }

        private String canonical() {
            return user + ":" + company + ":" + broker + ":" + accountActive;
        }

        @Override public String toString() { return "Identity[受限]"; }
    }

    @Override public String toString() { return "MarketingHandoffIdentityReceipt[受限]"; }
}
