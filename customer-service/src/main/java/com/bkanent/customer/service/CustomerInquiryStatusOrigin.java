package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.entity.CustomerListingInquiryEntity;
import java.time.Instant;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public final class CustomerInquiryStatusOrigin {
    private final JdbcTemplate jdbc;

    public CustomerInquiryStatusOrigin(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void record(CustomerEntity customer, CustomerListingInquiryEntity inquiry, String before) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("咨询状态和原证据必须同一事务");
        }
        var auth = AuthzRequestScope.requireCurrent();
        Long actor = AuthzRequestScope.actorId();
        Long broker = AuthzRequestScope.businessIdentity("BROKER");
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        // 只记录本人已核验的原咨询；旧代理权限、后台复查和历史补录都不能借用本证据。
        if (company == null || company <= 0 || broker == null || broker <= 0 || actor <= 0
                || !AuthzRequestScope.hasOperation("customer.inquiry.write.own")
                || !actor.equals(customer.getOwnerUserId()) || !actor.equals(inquiry.getOwnerUserId())
                || !broker.equals(customer.getBrokerId()) || !broker.equals(inquiry.getBrokerId())
                || !"CUSTOMER".equals(customer.getProfileType()) || !"CONFIRMED".equals(inquiry.getValidationState())
                || inquiry.getCheckedListingVersion() == null || inquiry.getCheckedListingVersion().isBlank()
                || inquiry.getCheckedAt() == null) return;
        final RequestBinding binding;
        try {
            binding = AuthzRequestScope.requireOriginalIngress().binding();
        } catch (AuthzException unsigned) {
            if (unsigned.code() != AuthzErrorCode.PERMISSION_DENIED) throw unsigned;
            return;
        }
        if (!"gateway".equals(binding.callerService()) || !"customer-service".equals(binding.audience())
                || !"PUT".equals(binding.method()) || !binding.query().isEmpty()
                || !("/customers/inquiries/" + inquiry.getId() + "/status").equals(binding.targetPath())) return;
        // 当前路径只变状态，不重签房源版；一个核验版本表示前后相同，只存有据的摘要。
        jdbc.update("""
                INSERT INTO customer_inquiry_status_origin(inquiry_id,status_after,status_before,action_code,company_id,
                    actor_user_id,responsible_broker_id,listing_id,checked_listing_version,checked_at,occurred_ms,
                    ingress_body_sha256,signed_scope_sha256)
                VALUES (?,?,?,'OWNER_STATUS_UPDATE',?,?,?,?,?,?,?,?,?)
                """, inquiry.getId(), inquiry.getStatus(), before, company, actor, broker, inquiry.getListingId(),
                inquiry.getCheckedListingVersion(), inquiry.getCheckedAt(), Instant.now().toEpochMilli(),
                binding.bodyHash(), AuthzCanonicalHash.signedResponseHash(auth));
        AuthzRequestScope.requireOperation("customer.inquiry.write.own");
    }
}
