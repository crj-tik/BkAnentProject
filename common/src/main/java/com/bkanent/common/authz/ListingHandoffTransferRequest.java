package com.bkanent.common.authz;

import com.bkanent.common.authz.ListingHandoffTransferReceipt.Subject;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 交接核对专用命令。管理员只选本次事项，过户事实由服务端从已核归档构造。 */
public record ListingHandoffTransferRequest(Selection selection, Subject subject, long expiresAt) implements Serializable {
    public static final String MARKETING = "marketing-content-service";
    public static final String LISTING = "listing-master-service";
    public static final String PATH = "/marketing/handoff/transfer-check";

    public ListingHandoffTransferRequest {
        AuthzContract.require(selection != null && subject != null && expiresAt > 0
                && expiresAt <= Instant.MAX.getEpochSecond()
                && selection.equals(new Selection(subject.outgoing(), subject.receiver(), subject.assignment(),
                        subject.department(), subject.archiveVersion(), subject.decisionId())));
    }

    public String callerHash(AuthzResponse ingress) {
        return AuthzCanonicalHash.bodyHash(String.join("\n", "bkanent:marketing:handoff-transfer-request:v1",
                AuthzCanonicalHash.signedResponseHash(ingress),
                AuthzCanonicalHash.bodyHash(ListingHandoffTransferReceipt.payload(subject, "transfer-request", 0, expiresAt)))
                .getBytes(StandardCharsets.US_ASCII));
    }

    public void requireOriginal(RequestBinding original, String credentialDigest, AuthzResponse ingress, Instant now) {
        selection.requireOriginal(original, credentialDigest, ingress, now);
        AuthzContract.check(expiresAt <= Math.min(original.expiresAtEpochSecond(), AuthzDeadlines.effectiveDeadline(
                        ingress.context(), ingress.snapshot(), ingress.freshness()))
                && now.getEpochSecond() < expiresAt, AuthzErrorCode.EXPIRED);
    }

    public record Selection(long outgoing, long receiver, UUID assignment, long department, long archiveVersion,
                            String decisionId) implements Serializable {
        public Selection {
            AuthzContract.require(outgoing > 0 && receiver > 0 && outgoing != receiver && assignment != null
                    && department > 0 && archiveVersion > 0 && decisionId != null
                    && decisionId.matches("(?:mgd-)?[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"));
        }

        public byte[] ingressBody() {
            return String.join("\n", List.of("marketing-handoff-transfer-selection-v1", Long.toString(outgoing),
                    Long.toString(receiver), assignment.toString(), Long.toString(department),
                    Long.toString(archiveVersion), decisionId)).getBytes(StandardCharsets.US_ASCII);
        }

        public void requireOriginal(RequestBinding original, String digest, AuthzResponse ingress, Instant now) {
            var context = ingress.context();
            // 两边都验原管理员精确请求，另一个动作、公司部门或被改写的事项不能复用签名。
            AuthzContract.check(original != null && "gateway".equals(original.callerService())
                    && MARKETING.equals(original.audience()) && MARKETING.equals(context.audience())
                    && "POST".equals(original.method()) && PATH.equals(original.originalPath())
                    && PATH.equals(original.targetPath()) && original.query().isEmpty()
                    && original.runId() == null && original.sessionId() == null
                    && context.runId() == null && context.sessionId() == null
                    && original.requestId().equals(context.requestId()) && original.nonce().equals(context.nonce())
                    && original.policyDigest().equals(context.policyDigest())
                    && original.bodyHash().equals(AuthzCanonicalHash.bodyHash(ingressBody()))
                    && context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(digest, original))
                    && original.issuedAtEpochSecond() <= now.getEpochSecond()
                    && now.getEpochSecond() < original.expiresAtEpochSecond(), AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    @Override public String toString() { return "ListingHandoffTransferRequest[受限]"; }
}
