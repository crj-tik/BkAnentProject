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
import org.springframework.dao.DuplicateKeyException;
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
        String type = profile.getProfileType();
        boolean buyer = "CUSTOMER".equals(type);
        Long originalStore = auth.context().orgStoreId();
        // 只认 Auth 签出的唯一现行组织门店，不拿旧业务门店号或管理代录认定原店。
        // 仅已有同本人经纪、实际建档操作与原门店，兼任还需本次 Auth 纯角色正证，不把管理代录当原店。
        boolean recordStore = originalStore != null && originalStore > 0
                && com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(auth);
        if ((!buyer && !"OWNER".equals(type)) || (!buyer && !recordStore) || company == null || company <= 0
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
                || !binding.originalPath().equals(binding.targetPath())
                || !java.util.Set.of("/customers","/customers/registrations").contains(binding.originalPath())) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("客户建档与原证据必须同一事务");
        }
        long recordedMs = Instant.now().toEpochMilli();
        String ingressDigest = AuthzCanonicalHash.requestBindingHash(binding);
        String scopeDigest = AuthzCanonicalHash.signedResponseHash(auth);
        if (recordStore) {
            try {
                int stored = jdbc.update("""
                        INSERT INTO customer_profile_original_store(profile_id,profile_type,company_id,store_org_id,
                            initial_owner_user_id,initial_broker_id,initial_identity_revision,created_ms,
                            ingress_binding_sha256,signed_scope_sha256)
                        SELECT id,profile_type,?,?,?,?,identity_revision,?,?,? FROM customer_profile
                        WHERE id=? AND deleted=0 AND profile_type=? AND owner_user_id=? AND broker_id=?
                        """, company, originalStore, actor, broker, recordedMs, ingressDigest, scopeDigest,
                        profile.getId(), type, actor, broker);
                if (stored != 1) throw new IllegalStateException("找不到本次建档的确切初始归属");
            } catch (DuplicateKeyException replay) {
                // 同一已签建档请求不能造第二条原归属；和新增档案一起回滚，不伪造成功回执。
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            }
        }
        if (buyer) {
            // 原 2660 买方凭证保持结构和旧签发范围，不能代替原店证据。
            int inserted = jdbc.update("""
                    INSERT INTO customer_profile_creation_origin(profile_id,company_id,actor_user_id,responsible_broker_id,
                        initial_identity_revision,created_ms,ingress_binding_sha256,signed_scope_sha256)
                    SELECT id,?,?,?,identity_revision,?,?,? FROM customer_profile
                    WHERE id=? AND deleted=0 AND profile_type='CUSTOMER' AND owner_user_id=? AND broker_id=?
                    """, company, actor, broker, recordedMs, ingressDigest, scopeDigest, profile.getId(), actor, broker);
            if (inserted != 1) throw new IllegalStateException("找不到本次建档原始身份修订");
        }
        AuthzRequestScope.requireOperation("customer.create");
    }
}
