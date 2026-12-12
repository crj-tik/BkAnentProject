package com.bkanent.common.authz;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

/** 内部交接登记的定序原命令；不承载凭据、操作者、公司或客户端自报经纪号。 */
public record MarketingHandoffIdentityCommand(Action action, long outgoing, long receiver, long expectedVersion,
                                               String evidenceCode, Instant validFrom, Instant expiresAt) implements Serializable {
    public MarketingHandoffIdentityCommand {
        AuthzContract.require(action != null && receiver > 0 && expectedVersion >= 0
                && (action == Action.ASSIGN ? outgoing > 0 && outgoing != receiver : outgoing == 0)
                && evidenceCode != null && evidenceCode.matches("[A-Za-z0-9._:-]{1,96}")
                && validFrom != null && expiresAt != null && validFrom.isBefore(expiresAt));
    }

    public byte[] ingressBody() {
        // 只接这组稳定字段及顺序，任何人物、动作、证据或版本变化都会改变原请求摘要。
        return String.join("\n", List.of("marketing-handoff-registration-v1", action.name(),
                Long.toString(outgoing), Long.toString(receiver), Long.toString(expectedVersion), evidenceCode,
                validFrom.toString(), expiresAt.toString())).getBytes(StandardCharsets.UTF_8);
    }

    public String callerRequestHash(AuthzResponse ingress) {
        String bound = "marketing-handoff-identity-v1\n" + AuthzCanonicalHash.signedResponseHash(ingress)
                + "\n" + AuthzCanonicalHash.bodyHash(ingressBody());
        return AuthzCanonicalHash.bodyHash(bound.getBytes(StandardCharsets.US_ASCII));
    }

    public void requireOriginal(RequestBinding original, String credentialDigest, AuthzResponse ingress, Instant now) {
        var context = ingress.context();
        String path = action.registrationPath();
        // Auth 和 Marketing 共用原命令的精确绑定规则；服务签名不能扩大原授权的作用域。
        AuthzContract.check(original != null && "gateway".equals(original.callerService())
                && "marketing-content-service".equals(original.audience())
                && original.audience().equals(context.audience()) && "POST".equals(original.method())
                && path.equals(original.originalPath()) && path.equals(original.targetPath()) && original.query().isEmpty()
                && original.runId() == null && original.sessionId() == null
                && context.runId() == null && context.sessionId() == null
                && original.requestId().equals(context.requestId()) && original.nonce().equals(context.nonce())
                && original.policyDigest().equals(context.policyDigest())
                && original.bodyHash().equals(AuthzCanonicalHash.bodyHash(ingressBody()))
                && context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest, original))
                && now.getEpochSecond() < original.expiresAtEpochSecond(), AuthzErrorCode.PERMISSION_DENIED);
    }

    public enum Action {
        ASSIGN(MarketingHandoffOperations.ASSIGN, "/marketing/handoff/assignments"),
        VERIFY_DUTY(MarketingHandoffOperations.VERIFY_DUTY, "/marketing/handoff/duty-verifications");

        private final String operation;
        private final String registrationPath;

        Action(String operation, String registrationPath) {
            this.operation = operation;
            this.registrationPath = registrationPath;
        }

        public String operation() { return operation; }
        public String registrationPath() { return registrationPath; }
    }

    @Override public String toString() { return "MarketingHandoffIdentityCommand[受限]"; }
}
