package com.bkanent.customer.service.impl;

import com.bkanent.common.authz.AuthzErrorCode;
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

    void requireRead(CustomerEntity profile, String operation, String wideOperation) {
        Role role = current(profile);
        AuthzRequestScope.requireUserOrLegacyBrokerOwnership(role.owner(), role.broker(), operation, wideOperation);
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
