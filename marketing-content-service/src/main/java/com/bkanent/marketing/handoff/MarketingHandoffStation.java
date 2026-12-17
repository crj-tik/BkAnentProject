package com.bkanent.marketing.handoff;

import static com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.canonicalKey;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.MarketingHandoffEffectiveMove;
import com.bkanent.common.authz.MarketingHandoffIdentityCommand;
import com.bkanent.common.authz.MarketingHandoffIdentityReceipt;
import com.bkanent.common.authz.MarketingHandoffOperations;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Conflict;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Kind;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Subject;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 内部登记切片。未注册入口，未签发交接办理权限。 */
final class MarketingHandoffStation {
    static final String ASSIGN = MarketingHandoffOperations.ASSIGN;
    static final String VERIFY_DUTY = MarketingHandoffOperations.VERIFY_DUTY;
    private static final String MARKETING = "marketing-content-service";
    private static final SecureRandom NONCE = new SecureRandom();

    private final MarketingHandoffEvidenceLedger ledger;
    private final AuthIdentityClient identityClient;
    private final Map<String, PublicKey> authReceiptKeys;
    private final String serviceKeyId;
    private final PrivateKey serviceKey;
    private final Clock clock;

    MarketingHandoffStation(MarketingHandoffEvidenceLedger ledger, AuthIdentityClient identityClient,
            Map<String, PublicKey> authReceiptKeys, String serviceKeyId, PrivateKey serviceKey, Clock clock) {
        this.ledger = Objects.requireNonNull(ledger);
        this.identityClient = Objects.requireNonNull(identityClient);
        this.authReceiptKeys = Map.copyOf(authReceiptKeys);
        this.serviceKeyId = Objects.requireNonNull(serviceKeyId);
        this.serviceKey = Objects.requireNonNull(serviceKey);
        this.clock = Objects.requireNonNull(clock);
    }

    void register(MarketingHandoffIdentityCommand command, RequestBinding original, String credentialDigest) {
        if (MarketingHandoffEffectiveMove.reserved(command)) throw denied();
        Kind kind = command.action() == MarketingHandoffIdentityCommand.Action.ASSIGN ? Kind.ASSIGNMENT : Kind.DUTY;
        var admin = require(kind);
        var ingress = AuthzRequestScope.requireCurrent();
        if (admin.actor() == command.receiver()) throw denied();
        command.requireOriginal(original, credentialDigest, ingress, clock.instant());
        var proof = proof(command, original, ingress);
        final MarketingHandoffIdentityReceipt receipt;
        try {
            receipt = identityClient.check(command, original, credentialDigest, ingress, proof);
        } catch (AuthzException rejected) {
            throw rejected;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        // 没有 Auth 原回执不写；即使返回成功，也必须与本次命令、服务证明及主体完全对应。
        if (receipt == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        requireSame(kind, admin);
        if (AuthzRequestScope.requireCurrent() != ingress) throw denied();
        var now = clock.instant();
        command.requireOriginal(original, credentialDigest, ingress, now);
        receipt.verify(command, ingress, proof, authReceiptKeys, now);
        // 有效账号只证明身份。专项管理员的明确操作才产生指派或独立的在岗证据。
        ledger.recordCanonical(kind, command.expectedVersion(),
                new Subject(admin.company(), command.outgoing(), command.receiver(), receipt.receiver().broker()),
                admin.actor(), command.evidenceCode(), command.validFrom(), command.expiresAt());
    }

    UUID registerEffectiveMove(MarketingHandoffIdentityCommand command, RequestBinding original, String credentialDigest,
            MarketingHandoffMoveCase cases, EffectiveMoveClient client) {
        var locator=MarketingHandoffEffectiveMove.locator(command);
        var admin=require(Kind.ASSIGNMENT);
        if (cases==null || client==null || !cases.owns(ledger) || admin.actor()==command.receiver()) throw denied();
        var ingress=AuthzRequestScope.requireCurrent();
        command.requireOriginal(original,credentialDigest,ingress,clock.instant());
        var proof=proof(command,original,ingress);
        final MarketingHandoffEffectiveMove.VerifiedAssignment result;
        try { result=client.check(command,original,credentialDigest,ingress,proof); }
        catch (AuthzException rejected) { throw rejected; }
        catch (RuntimeException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
        if (result==null || result.identity()==null || result.move()==null) throw denied();
        Runnable stillVerified=()->{
            requireSame(Kind.ASSIGNMENT,admin);
            if (AuthzRequestScope.requireCurrent()!=ingress) throw denied();
            var now=clock.instant();
            command.requireOriginal(original,credentialDigest,ingress,now);
            result.identity().verify(command,ingress,proof,authReceiptKeys,now);
            result.move().verify(command,result.identity(),authReceiptKeys);
        };
        stillVerified.run();
        // 原签名、专项人员回执及真实调动同在；不开放入口，也不从现在的经纪人推断旧案。
        return cases.bind(command,locator,result.move().fact(),admin.actor(),result.identity().receiver().broker(),stillVerified);
    }

    @FunctionalInterface interface EffectiveMoveClient {
        MarketingHandoffEffectiveMove.VerifiedAssignment check(MarketingHandoffIdentityCommand command, RequestBinding original,
                String credentialDigest, AuthzResponse ingress, CallerProof proof);
    }

    private CallerProof proof(MarketingHandoffIdentityCommand command, RequestBinding original, AuthzResponse ingress) {
        long issued = clock.instant().getEpochSecond();
        long expires = Math.min(issued + 10, Math.min(original.expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(ingress.context(), ingress.snapshot(), ingress.freshness())));
        if (issued >= expires) throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] nonce = new byte[32];
        NONCE.nextBytes(nonce);
        return AuthzSignature.sign(new CallerProof(MARKETING, "auth-service",
                AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY, UUID.randomUUID().toString(),
                command.callerRequestHash(ingress), Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),
                issued, expires, AuthzContract.ALGORITHM, serviceKeyId, null), serviceKey);
    }

    void revoke(Kind kind, long anchorUser, long expected, String reasonCode) {
        var admin = require(kind);
        var key = canonicalKey(kind, admin.company(), anchorUser);
        var old = ledger.latest(key).orElseThrow(Conflict::new);
        if (old.subject().company() != admin.company() || old.subject().receiver() == admin.actor()) throw denied();
        // 撤回不能依赖接手人仍然可登录；失去资格后仍应能撤销现行记录。
        requireSame(kind, admin);
        ledger.revoke(key, expected, old.subject(), admin.actor(), reasonCode);
    }

    private static Admin require(Kind kind) {
        Objects.requireNonNull(kind);
        AuthzRequestScope.requireOperation(kind == Kind.ASSIGNMENT ? ASSIGN : VERIFY_DUTY);
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (company == null || company < 1) throw denied();
        return new Admin(AuthzRequestScope.actorId(), company);
    }

    private static void requireSame(Kind kind, Admin expected) {
        if (!require(kind).equals(expected)) throw denied();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    interface AuthIdentityClient {
        MarketingHandoffIdentityReceipt check(MarketingHandoffIdentityCommand command, RequestBinding original,
                String credentialDigest, AuthzResponse ingress, CallerProof proof);
    }

    private record Admin(long actor, long company) { }
}
