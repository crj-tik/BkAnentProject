package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.customer.entity.CustomerEntity;
import java.time.Instant;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public final class CustomerProfileCreationOrigin {
    private final JdbcTemplate jdbc;

    public CustomerProfileCreationOrigin(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void record(CustomerEntity profile) {
        var auth = AuthzRequestScope.requireCurrent();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        Long broker = AuthzRequestScope.businessIdentity("BROKER");
        Long actor = AuthzRequestScope.actorId();
        // 只给真实本人买方档案留下起点，旧调用和未知公司不推定原属。
        if (!"CUSTOMER".equals(profile.getProfileType()) || company == null || company <= 0
                || broker == null || broker <= 0 || actor == null || actor <= 0
                || !actor.equals(profile.getOwnerUserId()) || !broker.equals(profile.getBrokerId())
                || !AuthzRequestScope.hasOperation("customer.create")) return;
        final RequestBinding binding;
        try {
            binding = AuthzRequestScope.requireOriginalIngress().binding();
        } catch (AuthzException unsigned) {
            if (unsigned.code() != AuthzErrorCode.PERMISSION_DENIED) throw unsigned;
            return;
        }
        if (!"gateway".equals(binding.callerService()) || !"customer-service".equals(binding.audience())
                || !"POST".equals(binding.method()) || !binding.query().isEmpty()
                || !"/customers".equals(binding.originalPath()) || !"/customers".equals(binding.targetPath())) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("客户建档与原证据必须同一事务");
        }
        // 读取本事务新行的初始身份修订；不保存客户资料或签名原件。
        int inserted = jdbc.update("""
                INSERT INTO customer_profile_creation_origin(profile_id,company_id,actor_user_id,responsible_broker_id,
                    initial_identity_revision,created_ms,ingress_binding_sha256,signed_scope_sha256)
                SELECT id,?,?,?,identity_revision,?,?,? FROM customer_profile
                WHERE id=? AND deleted=0 AND profile_type='CUSTOMER' AND owner_user_id=? AND broker_id=?
                """, company, actor, broker, Instant.now().toEpochMilli(), AuthzCanonicalHash.requestBindingHash(binding),
                AuthzCanonicalHash.signedResponseHash(auth), profile.getId(), actor, broker);
        if (inserted != 1) throw new IllegalStateException("找不到本次建档原始身份修订");
        AuthzRequestScope.requireOperation("customer.create");
    }
}
