package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.MarketingHandoffIdentityCommand;
import com.bkanent.common.authz.RequestBinding;
import java.time.Clock;
import java.time.Instant;
import java.security.PublicKey;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 仅内部验证，不发布 Web/RPC，不在运行配置安装服务许可。 */
final class MarketingHandoffIdentityAdmission {
    static final String CALLER = "marketing-content-service";
    static final String AUTH = "auth-service";
    private final AuthorizationRepository repository;
    private final MarketingHandoffIdentityQuery query;
    private final Map<String, PublicKey> authorityKeys;
    private final Map<String, PublicKey> marketingKeys;
    private final Set<AuthzRpcOperation> marketingAcl;
    private final Clock clock;

    MarketingHandoffIdentityAdmission(AuthorizationRepository repository, Map<String, PublicKey> authorityKeys,
                                      Map<String, PublicKey> marketingKeys, Set<AuthzRpcOperation> marketingAcl, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.authorityKeys = Map.copyOf(authorityKeys);
        this.marketingKeys = Map.copyOf(marketingKeys);
        this.marketingAcl = Set.copyOf(marketingAcl);
        this.clock = Objects.requireNonNull(clock);
        this.query = new MarketingHandoffIdentityQuery(repository, clock);
    }

    Result check(MarketingHandoffIdentityCommand command, RequestBinding original, String credentialDigest,
                 AuthzResponse ingress, CallerProof proof) {
        if (command == null || original == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, AUTH, AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY,
                proof.requestId(), command.callerRequestHash(ingress), proof.nonce(), marketingAcl, marketingKeys, now);
        var context = ingress.context();
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorityKeys, now)) {
            AuthzRequestScope.requireOperation(command.action().operation());
            String path = command.action().registrationPath();
            long deadline = AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness());
            // 下游只接受真实 Gateway 原命令的定序字节；营销签名本身不能换人、换动作或扩展期限。
            if (!"gateway".equals(original.callerService()) || !CALLER.equals(original.audience()) || !"POST".equals(original.method())
                    || !path.equals(original.originalPath()) || !path.equals(original.targetPath()) || !original.query().isEmpty()
                    || original.runId() != null || original.sessionId() != null || context.runId() != null || context.sessionId() != null
                    || !original.requestId().equals(context.requestId()) || !original.nonce().equals(context.nonce())
                    || !original.policyDigest().equals(context.policyDigest())
                    || !original.bodyHash().equals(AuthzCanonicalHash.bodyHash(command.ingressBody()))
                    || !context.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest, original))
                    || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(deadline, original.expiresAtEpochSecond())
                    || now.getEpochSecond() >= original.expiresAtEpochSecond()) throw denied();

            // 验签以及原命令匹配后才消耗 nonce；目录不可用也不能再次使用同一服务证明。
            if (!repository.consumeNonce(CALLER, proof.keyId(),
                    AuthzCanonicalHash.bodyHash(proof.nonce().getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                    now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return switch (command.action()) {
                case ASSIGN -> {
                    var pair = query.forAssignment(command.outgoing(), command.receiver());
                    yield new Result(pair.outgoing(), pair.receiver());
                }
                case VERIFY_DUTY -> new Result(null, query.forDuty(command.receiver()));
            };
        }
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    record Result(MarketingHandoffIdentityQuery.Identity outgoing, MarketingHandoffIdentityQuery.Identity receiver) { }
}
