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
import com.bkanent.common.authz.MarketingHandoffIdentityReceipt;
import com.bkanent.common.authz.RequestBinding;
import java.time.Clock;
import java.time.Instant;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 核对调用服务与原签名命令；演习传输另行受控，默认不安装服务许可。 */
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

    MarketingHandoffIdentityReceipt checkAndIssue(MarketingHandoffIdentityCommand command, RequestBinding original,
            String credentialDigest, AuthzResponse ingress, CallerProof proof, String receiptKeyId, PrivateKey receiptKey) {
        // 查询被拒或目录失败时不签回执；签回执时重新取时，慢查询不能延长原授权。
        var result = check(command, original, credentialDigest, ingress, proof);
        return MarketingHandoffIdentityReceipt.issue(command, ingress, proof, toReceiptIdentity(result.outgoing()),
                toReceiptIdentity(result.receiver()), receiptKeyId, receiptKey, clock.instant());
    }

    com.bkanent.common.authz.MarketingHandoffEffectiveMove.VerifiedAssignment checkAndIssueForEffectiveMove(
            MarketingHandoffIdentityCommand command, RequestBinding original, String credentialDigest, AuthzResponse ingress,
            CallerProof proof, String receiptKeyId, PrivateKey receiptKey, Instant activation) {
        if (command==null || activation==null) throw denied();
        var locator=com.bkanent.common.authz.MarketingHandoffEffectiveMove.locator(command);
        // 复用原权限及签名检查；事实未命中也不能退还服务 nonce。
        var result=check(command,original,credentialDigest,ingress,proof);
        return repository.withWriterLock(()->{
            var now=clock.instant();
            try (var ignored=AuthzRequestScope.verifyAndOpenForwarded(ingress,CALLER,authorityKeys,now)) {
                // 在同一目录锁下重新核管理员和相同人员，再取真正生效的移出/移入来源。
                var live=query.forAssignment(command.outgoing(),command.receiver());
                if (!live.outgoing().equals(result.outgoing()) || !live.receiver().equals(result.receiver())) throw denied();
                var move=query.effectiveMove(locator.event(),command.outgoing(),command.receiver(),activation);
                now=clock.instant();
                command.requireOriginal(original,credentialDigest,ingress,now);
                var identity=MarketingHandoffIdentityReceipt.issue(command,ingress,proof,toReceiptIdentity(result.outgoing()),
                        toReceiptIdentity(result.receiver()),receiptKeyId,receiptKey,now);
                return new com.bkanent.common.authz.MarketingHandoffEffectiveMove.VerifiedAssignment(identity,
                        com.bkanent.common.authz.MarketingHandoffEffectiveMove.issue(move,command,identity,receiptKeyId,receiptKey));
            }
        });
    }

    private static MarketingHandoffIdentityReceipt.Identity toReceiptIdentity(MarketingHandoffIdentityQuery.Identity value) {
        return value == null ? null : new MarketingHandoffIdentityReceipt.Identity(
                value.user(), value.company(), value.broker(), value.accountActive());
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
            command.requireOriginal(original, credentialDigest, ingress, now);
            long deadline = AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness());
            if (proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(deadline, original.expiresAtEpochSecond())) throw denied();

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
