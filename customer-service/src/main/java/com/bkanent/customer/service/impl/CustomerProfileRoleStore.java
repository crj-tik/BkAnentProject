package com.bkanent.customer.service.impl;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.customer.entity.CustomerEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Locale;
import java.util.Objects;

/** 当前单角色真源；未来多角色须使用单独已受权的选择和变更流程。 */
@Component
final class CustomerProfileRoleStore {
    private final JdbcTemplate jdbc;

    CustomerProfileRoleStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Role(String code, Long owner, Long broker, long version) {}

    private Role current(CustomerEntity profile) {
        var roles = jdbc.query(
                "SELECT role_code,owner_user_id,broker_id,role_version FROM customer_profile_role WHERE profile_id=?",
                (rs, index) -> new Role(rs.getString(1), rs.getObject(2, Long.class),
                        rs.getObject(3, Long.class), rs.getLong(4)), profile.getId());
        if (roles.isEmpty()) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if (roles.size() != 1 || profile.getProfileType() == null)
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        Role role = roles.get(0);
        // 真源与兼容主档必须是同一当前事实；不以任一侧漂移自动授予权限。
        if (!role.code().equals(profile.getProfileType().toUpperCase(Locale.ROOT))
                || !Objects.equals(role.owner(), profile.getOwnerUserId())
                || !Objects.equals(role.broker(), profile.getBrokerId())
                || role.version() < 1)
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        return role;
    }

    void assertCurrent(CustomerEntity profile) {
        current(profile);
    }

    long requireRead(CustomerEntity profile, String operation, String wideOperation) {
        Role role = current(profile);
        AuthzRequestScope.requireUserOrLegacyBrokerOwnership(role.owner(), role.broker(), operation, wideOperation);
        if ("customer.match.own".equals(operation) || "customer.match.all".equals(operation))
            requireBuyerMatchScope(profile, role, AuthzRequestScope.actorId(),
                    AuthzRequestScope.businessIdentity("BROKER"),
                    AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY),
                    wideOperation!=null && AuthzRequestScope.hasOperation(wideOperation));
        else if (wideOperation != null && java.util.Set.of("customer.read.all", "customer.follow.read.all",
                "customer.entrust.read.all","customer.favorite.read.all").contains(operation))
            requireCompanyScope(profile, role, AuthzRequestScope.actorId(), AuthzRequestScope.businessIdentity("BROKER"),
                    AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY), true);
        return role.version();
    }

    long requireWorkflowMatch(CustomerEntity profile) {
        // 仅消费已由官方 A2A 入站核实的本次委托，既非请求自报身份，也不是伪造 HTTP 上下文。
        var lease=com.bkanent.common.a2a.A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String operation=lease.requireDelegatedOperation();
        if(!"customer.match.own".equals(operation)&&!"customer.match.all".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var identity=lease.authorizationContext();
        Role role=current(profile);
        requireBuyerMatchScope(profile,role,Long.parseLong(identity.actorId()),
                identity.businessIdentities().get("BROKER"),identity.businessIdentities().get(AuthzContract.COMPANY_IDENTITY),
                "customer.match.all".equals(operation));
        lease.verify();
        return role.version();
    }

    long requireMemoryMatch(CustomerEntity profile,com.bkanent.common.authz.AuthorizationContext context){
        // 调用者已核 Auth 签名和新运行，仅按原客户当前角色、公司和独立匹配权限判定。
        var role=current(profile);
        boolean wide=context.allowedOperations().contains("customer.match.all");
        if(!wide&&!context.allowedOperations().contains("customer.match.own"))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        requireBuyerMatchScope(profile,role,Long.parseLong(context.actorId()),context.businessIdentities().get("BROKER"),context.companyId(),wide);
        return role.version();
    }

    long requireWorkflowDemandWrite(CustomerEntity profile) {
        var lease=com.bkanent.common.a2a.A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String operation=lease.requireDelegatedOperation();
        if(!"customer.update.own".equals(operation)&&!"customer.update.all".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var identity=lease.authorizationContext();
        Role role=current(profile);
        // 同一实际买方源的当前写关系及公司校验，权限不由原匹配或管理员角色名推导。
        requireBuyerMatchScope(profile,role,Long.parseLong(identity.actorId()),
                identity.businessIdentities().get("BROKER"),identity.businessIdentities().get(AuthzContract.COMPANY_IDENTITY),
                "customer.update.all".equals(operation));
        lease.verify();
        return role.version();
    }

    private void requireBuyerMatchScope(CustomerEntity profile, Role role, long actor, Long broker, Long company, boolean wide) {
        // HTTP 和结构动作共用实际买方/原负责人/原公司判定；不从读权限、管理员标记推导匹配。
        if (!"CUSTOMER".equals(role.code())) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        requireCompanyScope(profile, role, actor, broker, company, wide);
    }
    private void requireCompanyScope(CustomerEntity profile, Role role, long actor, Long broker, Long company, boolean wide) {
        boolean own = role.owner() != null ? role.owner() == actor
                : role.broker() != null && Objects.equals(role.broker(), broker);
        if(!wide&&!own)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        // 真实买方起点与原店证据都记录原公司；缺原店不等于缺公司，不从当前经纪人归属猜测。
        // 两份已存在真源不一致时必须拒绝，而不能任选一份。
        var origins = jdbc.query("SELECT company_id FROM customer_profile_creation_origin WHERE profile_id=? "
                        + "UNION SELECT company_id FROM customer_profile_original_store WHERE profile_id=?",
                (rs, index) -> rs.getObject(1, Long.class), profile.getId(), profile.getId());
        if (origins.size() > 1) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        if (origins.isEmpty() || origins.get(0) == null || origins.get(0) <= 0) {
            // 没有可核实公司来源时保留既有本人关系，不猜为当前公司让跨负责人匹配通过。
            if (!own) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            return;
        }
        if (company == null || company <= 0) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if (!company.equals(origins.get(0))) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    void confirmSignedCreation(CustomerEntity profile) {
        AuthzRequestScope.requireOperation("customer.create");
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !Objects.equals(profile.getOwnerUserId(), actor)
                || !Objects.equals(profile.getBrokerId(), broker))
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        Role role = current(profile);
        // 仅真实当前签名创建可标记创建人；迁移历史不补猜原人。
        int changed = jdbc.update("UPDATE customer_profile_role SET created_by_user_id=?,source_kind='SIGNED_CREATE' "
                + "WHERE profile_id=? AND role_code=? AND owner_user_id=? AND broker_id=? "
                + "AND role_version=1 AND source_kind='PROFILE_INSERT' AND created_by_user_id IS NULL",
                actor, profile.getId(), role.code(), actor, broker);
        if (changed != 1) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
}
