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

    com.bkanent.common.authz.MarketingHandoffEffectiveMove.Fact effectiveMove(java.util.UUID event, long outgoing,
            long receiver, Instant activation) {
        return effectiveMove(event,outgoing,receiver,activation,MarketingHandoffOperations.ASSIGN);
    }

    void requireEffectiveDuty(java.util.UUID event,long receiver,Instant activation) {
        underCurrentScope(MarketingHandoffOperations.VERIFY_DUTY,receiver,(company,now)->{
            var rows=repository.jdbc().queryForList("""
                    SELECT user_id FROM auth_work_store_membership_event
                    WHERE auth_event_id=? AND event_slot='CLOSE' AND action_code='MOVE_OUT' AND company_id=? LIMIT 2
                    """,Long.class,event.toString(),company);
            if (rows.size()!=1) throw denied();
            return effectiveMove(event,rows.get(0),receiver,activation,MarketingHandoffOperations.VERIFY_DUTY);
        });
    }

    private com.bkanent.common.authz.MarketingHandoffEffectiveMove.Fact effectiveMove(java.util.UUID event,long outgoing,long receiver,
            Instant activation,String operation) {
        if (event==null || activation==null || outgoing<1 || receiver<1 || outgoing==receiver) throw denied();
        return underCurrentScope(operation,receiver,(company,now)->{
            var from=repository.snapshot(outgoing,now).orElseThrow(MarketingHandoffIdentityQuery::denied);
            var to=repository.snapshot(receiver,now).orElseThrow(MarketingHandoffIdentityQuery::denied);
            var destination=from.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY);
            var original=to.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY);
            if (!"ACTIVE".equals(from.status()) || !"ACTIVE".equals(to.status()) || !to.hasPermission("customer.inquiry.read.own",now)
                    || !company.equals(from.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    || !company.equals(to.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    || destination==null || original==null || destination.equals(original)
                    || !singleStore(outgoing,destination,now) || !singleStore(receiver,original,now)) throw denied();
            var at=java.sql.Timestamp.from(now);
            // 只认同一真实审计事件的一出一入；原映射、时点、操作者均相符，接手当前仍在原店。
            var rows=repository.jdbc().query("""
                    SELECT o.membership_id,o.store_business_id,o.store_org_revision,i.membership_id,o.event_at
                    FROM auth_work_store_membership_event o
                    JOIN auth_work_store_membership_event i ON i.auth_event_id=o.auth_event_id
                        AND i.event_slot='OPEN' AND i.action_code='MOVE_IN' AND i.user_id=o.user_id AND i.company_id=o.company_id
                        AND i.operator_user_id=o.operator_user_id AND i.event_at=o.event_at AND i.valid_from=o.event_at
                    JOIN auth_work_store_membership_event old ON old.membership_id=o.membership_id AND old.event_slot='OPEN'
                        AND old.user_id=o.user_id AND old.company_id=o.company_id AND old.store_org_id=o.store_org_id
                        AND old.store_business_id=o.store_business_id AND old.store_org_revision=o.store_org_revision
                        AND old.valid_from=o.valid_from
                    JOIN auth_org_membership previous ON previous.id=o.membership_id AND previous.user_id=o.user_id
                        AND previous.org_id=o.store_org_id AND previous.status='ENDED' AND previous.valid_until=o.event_at
                    JOIN auth_org_membership present ON present.id=i.membership_id AND present.user_id=i.user_id
                        AND present.org_id=i.store_org_id AND present.status='ACTIVE' AND present.is_primary=1
                        AND present.valid_from=i.valid_from AND (present.valid_until IS NULL OR present.valid_until>?)
                    JOIN auth_org_unit s ON s.id=o.store_org_id AND s.org_type='STORE' AND s.status='ACTIVE'
                        AND s.parent_id=o.company_id AND s.store_business_id=o.store_business_id AND s.revision=o.store_org_revision
                    JOIN auth_org_unit n ON n.id=i.store_org_id AND n.org_type='STORE' AND n.status='ACTIVE'
                        AND n.parent_id=i.company_id AND n.store_business_id=i.store_business_id AND n.revision=i.store_org_revision
                    WHERE o.auth_event_id=? AND o.event_slot='CLOSE' AND o.action_code='MOVE_OUT' AND o.user_id=? AND o.company_id=?
                        AND o.store_org_id=? AND i.store_org_id=? AND o.event_at<=? AND o.event_at>=?
                        AND NOT EXISTS (SELECT 1 FROM auth_work_store_membership_event c
                            WHERE c.membership_id=i.membership_id AND c.event_slot='CLOSE')
                        AND (SELECT COUNT(*) FROM auth_work_store_membership_event p WHERE p.auth_event_id=o.auth_event_id)=2
                        AND EXISTS (SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=o.auth_event_id
                            AND a.actor_id=o.operator_user_id AND a.action='ORG_MEMBER_MOVED' AND a.target_type='USER'
                            AND a.target_id=o.user_id AND a.created_at<=?)
                    LIMIT 2
                    """,(r,n)->new com.bkanent.common.authz.MarketingHandoffEffectiveMove.Fact(event,company,outgoing,original,
                    r.getLong(1),r.getLong(2),r.getLong(3),destination,r.getLong(4),r.getTimestamp(5).toInstant()),at,event.toString(),
                    outgoing,company,original,destination,at,java.sql.Timestamp.from(activation),at);
            if (rows.size()!=1) throw denied();
            return rows.get(0);
        });
    }

    private boolean singleStore(long user,long store,Instant now) {
        var at=java.sql.Timestamp.from(now);
        return repository.jdbc().queryForList("""
                SELECT m.org_id FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id AND o.org_type='STORE'
                WHERE m.user_id=? AND m.status='ACTIVE' AND (m.valid_from IS NULL OR m.valid_from<=?)
                    AND (m.valid_until IS NULL OR m.valid_until>?) LIMIT 2
                """,Long.class,user,at,at).equals(java.util.List.of(store));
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
