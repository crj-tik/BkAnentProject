package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.MarketingHandoffOperations;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Auth 内部窄查询，不注册 Web、Dubbo 或 Bean。未来传输入口仍须绑定调用服务和原请求参数；
 * 仅有转发用户凭据不能授权另一项人员查询。
 */
final class MarketingHandoffIdentityQuery {
    private final AuthorizationRepository repository;
    private final EffectivePermissionService calculator = new EffectivePermissionService();
    private final Clock clock;

    MarketingHandoffIdentityQuery(AuthorizationRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.clock = Objects.requireNonNull(clock);
    }

    Pair forAssignment(long outgoing, long receiver) {
        if (outgoing < 1 || receiver < 1 || outgoing == receiver) throw denied();
        return underCurrentScope(MarketingHandoffOperations.ASSIGN, receiver, (company, asOf) -> {
            var owner = identity(outgoing, company, asOf);
            var replacement = activeIdentity(receiver, company, asOf);
            if (owner.broker() == replacement.broker()) throw denied();
            return new Pair(owner, replacement);
        });
    }

    Identity forDuty(long receiver) {
        if (receiver < 1) throw denied();
        return underCurrentScope(MarketingHandoffOperations.VERIFY_DUTY, receiver,
                (company, asOf) -> activeIdentity(receiver, company, asOf));
    }

    private <T> T underCurrentScope(String operation, long receiver, BiFunction<Long, Instant, T> query) {
        AuthzRequestScope.requireOperation(operation);
        var context = AuthzRequestScope.requireCurrent().context();
        long actor = AuthzRequestScope.actorId();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (!"marketing-content-service".equals(context.audience()) || company == null || actor == receiver) throw denied();

        // 所有 Auth 变更共用写锁；在同一短事务检查现行管理员、组织及人员映射，拒绝尚未过期的旧签名。
        return repository.withWriterLock(() -> {
            Instant now = clock.instant();
            var current = calculator.calculate(repository.loadFacts(actor, now)
                    .orElseThrow(MarketingHandoffIdentityQuery::denied), now);
            if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                    || current.credentialEpoch() != context.credentialEpoch()
                    || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    || !current.permissions().contains(operation)) throw denied();
            var result = query.apply(company, now);
            AuthzRequestScope.requireOperation(operation);
            return result;
        });
    }

    private Identity activeIdentity(long user, long company, Instant now) {
        var identity = identity(user, company, now);
        if (!identity.accountActive()) throw denied();
        return identity;
    }

    private Identity identity(long user, long company, Instant now) {
        var facts = repository.loadFacts(user, now).orElseThrow(MarketingHandoffIdentityQuery::denied);
        Long org = facts.businessIdentities().get(AuthzContract.COMPANY_IDENTITY);
        Long broker = facts.businessIdentities().get("BROKER");
        if (facts.user().deleted() || !Objects.equals(org, company) || broker == null || broker < 1) throw denied();
        boolean active = facts.user().active() && "ACTIVE".equals(facts.user().status());
        // 账号有效只是身份状态，不签发在岗事实、交接权限或可复用凭证。
        return new Identity(user, company, broker, active);
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }

    record Identity(long user, long company, long broker, boolean accountActive) { }
    record Pair(Identity outgoing, Identity receiver) { }
}
