package com.bkanent.common.authz;

import com.bkanent.common.authz.ListingHandoffTransferReceipt.Subject;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 交接核对专用命令。管理员只选本次事项，过户事实由服务端从已核归档构造。 */
public record ListingHandoffTransferRequest(Selection selection, Subject subject, long expiresAt, Batch batch) implements Serializable {
    public static final String MARKETING = "marketing-content-service";
    public static final String LISTING = "listing-master-service";
    public static final String PATH = "/marketing/handoff/transfer-check";

    public ListingHandoffTransferRequest(Selection selection, Subject subject, long expiresAt) {
        this(selection, subject, expiresAt, null);
    }

    public ListingHandoffTransferRequest {
        AuthzContract.require(selection != null && subject != null && expiresAt > 0
                && expiresAt <= Instant.MAX.getEpochSecond()
                && selection.equals(new Selection(subject.outgoing(), subject.receiver(), subject.assignment(),
                        subject.department(), subject.archiveVersion(), subject.decisionId()))
                && (batch == null || batch.selections().contains(selection)));
    }

    public String callerHash(AuthzResponse ingress) {
        return AuthzCanonicalHash.bodyHash(String.join("\n", "bkanent:marketing:handoff-transfer-request:v1",
                AuthzCanonicalHash.signedResponseHash(ingress),
                AuthzCanonicalHash.bodyHash(ListingHandoffTransferReceipt.payload(subject, "transfer-request", 0, expiresAt)))
                .getBytes(StandardCharsets.US_ASCII));
    }

    public void requireOriginal(RequestBinding original, String credentialDigest, AuthzResponse ingress, Instant now) {
        if (batch == null) selection.requireOriginal(original, credentialDigest, ingress, now);
        else batch.requireOriginal(original, credentialDigest, ingress, now);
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
            ListingHandoffTransferRequest.requireOriginal(PATH, ingressBody(), original, digest, ingress, now);
        }
    }

    /** 一次签名只覆盖同一归档的有限原终审，不能事后添加事项。 */
    public record Batch(List<Selection> selections) implements Serializable {
        public static final String PATH = "/marketing/handoff/transfer-check-batch";
        public Batch {
            AuthzContract.require(selections != null && selections.size() >= 2 && selections.size() <= 8
                    && selections.stream().allMatch(Objects::nonNull));
            selections = selections.stream().sorted(Comparator.comparing(Selection::decisionId)).toList();
            var first = selections.get(0);
            AuthzContract.require(selections.stream().allMatch(s -> s.outgoing() == first.outgoing()
                    && s.receiver() == first.receiver() && s.assignment().equals(first.assignment())
                    && s.department() == first.department() && s.archiveVersion() == first.archiveVersion())
                    && selections.stream().map(Selection::decisionId).distinct().count() == selections.size());
        }

        public byte[] ingressBody() {
            var body = new StringBuilder("marketing-handoff-transfer-batch-v1");
            for (var selection : selections) {
                body.append('\n').append(new String(selection.ingressBody(), StandardCharsets.US_ASCII));
            }
            return body.toString().getBytes(StandardCharsets.US_ASCII);
        }

        public void requireOriginal(RequestBinding original, String digest, AuthzResponse ingress, Instant now) {
            ListingHandoffTransferRequest.requireOriginal(PATH, ingressBody(), original, digest, ingress, now);
        }
    }

    private static void requireOriginal(String path, byte[] body, RequestBinding original, String digest,
            AuthzResponse ingress, Instant now) {
        var context = ingress.context();
        // 两边都验原管理员精确请求，另一个动作、公司部门或被改写的事项不能复用签名。
        AuthzContract.check(original != null && "gateway".equals(original.callerService())
                && MARKETING.equals(original.audience()) && MARKETING.equals(context.audience())
                && "POST".equals(original.method()) && path.equals(original.originalPath())
                && path.equals(original.targetPath()) && original.query().isEmpty()
                && original.runId() == null && original.sessionId() == null
                && context.runId() == null && context.sessionId() == null
                && original.requestId().equals(context.requestId()) && original.nonce().equals(context.nonce())
                && original.policyDigest().equals(context.policyDigest())
                && original.bodyHash().equals(AuthzCanonicalHash.bodyHash(body))
                && context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(digest, original))
                && original.issuedAtEpochSecond() <= now.getEpochSecond()
                && now.getEpochSecond() < original.expiresAtEpochSecond(), AuthzErrorCode.PERMISSION_DENIED);
    }

    @Override public String toString() { return "ListingHandoffTransferRequest[受限]"; }
}
