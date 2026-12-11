package com.bkanent.marketing.handoff;

import static com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.canonicalKey;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Conflict;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Kind;
import com.bkanent.marketing.handoff.MarketingHandoffEvidenceLedger.Subject;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** 内部登记切片。未注册入口，未签发权限；人员目录只能由未来可信服务接入。 */
final class MarketingHandoffStation {
    static final String ASSIGN = com.bkanent.common.authz.MarketingHandoffOperations.ASSIGN;
    static final String VERIFY_DUTY = com.bkanent.common.authz.MarketingHandoffOperations.VERIFY_DUTY;
    private final MarketingHandoffEvidenceLedger ledger;
    private final IdentityDirectory directory;

    MarketingHandoffStation(MarketingHandoffEvidenceLedger ledger, IdentityDirectory directory) {
        this.ledger = Objects.requireNonNull(ledger);
        this.directory = Objects.requireNonNull(directory);
    }

    void assign(long outgoing, long receiver, long expected, String code, Instant from, Instant until) {
        var admin = require(Kind.ASSIGNMENT);
        if (outgoing < 1 || receiver < 1 || outgoing == receiver || admin.actor() == receiver) throw denied();
        var owner = resolve(outgoing, admin.company());
        var replacement = resolve(receiver, admin.company());
        // 原经办人可已被安全停权，但仍须由权威目录证实同组织身份；接手人须账号有效。
        if (!replacement.accountActive() || owner.broker() == replacement.broker()) throw denied();
        requireSame(Kind.ASSIGNMENT, admin);
        ledger.recordCanonical(Kind.ASSIGNMENT, expected,
                new Subject(admin.company(), outgoing, receiver, replacement.broker()), admin.actor(), code, from, until);
    }

    void verifyDuty(long receiver, long expected, String code, Instant observedAt, Instant until) {
        var admin = require(Kind.DUTY);
        if (receiver < 1 || admin.actor() == receiver) throw denied();
        var replacement = resolve(receiver, admin.company());
        if (!replacement.accountActive()) throw denied();
        // ACTIVE 只证明登录账户仍有效；只有具备专项操作的管理员明确登记才形成独立在岗证据。
        requireSame(Kind.DUTY, admin);
        ledger.recordCanonical(Kind.DUTY, expected,
                new Subject(admin.company(), 0, receiver, replacement.broker()), admin.actor(), code, observedAt, until);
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

    private Identity resolve(long user, long company) {
        final Optional<Identity> found;
        try {
            found = directory.lookup(user);
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        Identity result = found == null ? null : found.orElse(null);
        if (result == null || result.user() != user || result.company() != company || result.broker() < 1) throw denied();
        return result;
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

    interface IdentityDirectory {
        Optional<Identity> lookup(long userId);
    }

    record Identity(long user, long company, long broker, boolean accountActive) { }
    private record Admin(long actor, long company) { }
}
