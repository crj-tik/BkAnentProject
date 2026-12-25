package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.time.LocalDateTime;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public final class CustomerInquiryVerificationStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate writes;
    private CustomerHrCaseBusinessFence caseFence;
    private BuyerProjectAttributionStore buyerProjects;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindBuyerProjects(BuyerProjectAttributionStore actual){this.buyerProjects=actual;}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCaseFence(CustomerHrCaseBusinessFence fence){this.caseFence=fence;}

    public CustomerInquiryVerificationStore(JdbcTemplate jdbc, PlatformTransactionManager tx) {
        this.jdbc = jdbc;
        writes = new TransactionTemplate(tx);
        // 创建后的回调仍可能绑定旧连接，领取和落结果各用真正独立的短事务。
        writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Claim claim(long inquiryId, String eligibleState) {
        return writes.execute(ignored -> {
            var row = lock(inquiryId);
            if (row == null || row.closed() || !eligibleState.equals(row.validation())
                    || row.listingId() <= 0 || row.generation() == Long.MAX_VALUE) return null;
            authorize(row);
            if(!availableForVerification(row))return null;
            if (jdbc.update("UPDATE customer_listing_inquiry SET verification_generation=?,updated_at=updated_at WHERE id=?",
                    row.generation()+1, inquiryId) != 1) throw new IllegalStateException("咨询复查代次无法更新");
            return row.next();
        });
    }

    /** 本次确切原提交后同版核验，必须持真实原咨询及原回执代次；未取得结果不可算首次。 */
    public void confirmProject(Claim claim,com.bkanent.common.rpc.ListingInquiryVerifyResponse current,String createKey) {
        if(buyerProjects==null||createKey==null)return;
        writes.executeWithoutResult(ignored->{
            if(!buyerProjects.lockCurrentSource(claim.customerId(),claim.owner(),claim.broker()))return;
            var row=lock(claim.inquiryId());
            if(!claim.equals(row)||row.closed()||!"CONFIRMED".equals(row.validation())||!row.version().equals(current.listingVersion())
                    ||!AuthzRequestScope.present())return;
            authorize(row);
            if(!availableForVerification(row))return;
            boolean original=jdbc.query("""
                SELECT inquiry_id FROM customer_inquiry_command_receipt
                WHERE actor_user_id=? AND inquiry_id=? AND request_id=? AND operation='customer.inquiry.create' AND status='COMPLETED'
                """,(org.springframework.jdbc.core.ResultSetExtractor<Boolean>)r->r.next(),row.owner(),row.inquiryId(),createKey);
            if(original)buyerProjects.confirmEffective(row.inquiryId(),row.customerId(),row.owner(),row.broker(),current);
        });
    }

    public boolean apply(Claim claim, Change change) {
        return apply(claim, change, null);
    }

    public boolean apply(Claim claim, Change change, Observation observation) {
        return Boolean.TRUE.equals(writes.execute(ignored -> {
            var current = lock(claim.inquiryId());
            // 不同代次、业务状态、归属、咨询或核验版任意漂移，迟到回包不可写入。
            if (!claim.equals(current) || current.closed()) return false;
            authorize(current);
            if(!availableForVerification(current))return false;
            if (Objects.equals(current.validation(),change.validation()) && Objects.equals(current.version(),change.version())
                    && Objects.equals(current.checkedAt(),change.checkedAt())) return false;
            boolean updated = jdbc.update("""
                    UPDATE customer_listing_inquiry
                    SET validation_state=?, checked_listing_version=?, checked_at=?
                    WHERE id=? AND verification_generation=? AND status<>'CLOSED' AND deleted=0
                    """, change.validation(), change.version(), change.checkedAt(), current.inquiryId(), current.generation()) == 1;
            if (updated && observation != null) recordOwnPostCreate(current, change, observation);
            return updated;
        }));
    }

    private boolean availableForVerification(Claim current) {
        if(caseFence==null)return true;
        try {caseFence.requireInquiryWrite(current.inquiryId(),current.owner(),current.broker());return true;}
        catch(AuthzException deferred){
            // 正在原件切换时不落旧异步代次；失败不清原业务结果，也不代读/加权。
            if(deferred.code()==AuthzErrorCode.CONTEXT_CONFLICT || deferred.code()==AuthzErrorCode.PERMISSION_DENIED
                    ||deferred.code()==AuthzErrorCode.EXPIRED)return false;
            throw deferred;
        }
    }
    private void recordOwnPostCreate(Claim row, Change change, Observation observation) {
        // 只认创建后的原签动作降级；观察到的新版不是新确认。
        if (!AuthzRequestScope.present() || !"CONFIRMED".equals(row.validation())
                || !"NEEDS_RECHECK".equals(change.validation()) || row.version()==null || row.checkedAt()==null
                || !row.version().equals(change.version()) || !row.checkedAt().equals(change.checkedAt())
                || row.version().equals(observation.version())
                || observation.requestId()==null || observation.requestId().isBlank()) return;
        var auth = AuthzRequestScope.requireCurrent();
        Long actor=AuthzRequestScope.actorId(), broker=AuthzRequestScope.businessIdentity("BROKER"),
                company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (company==null || company<=0 || broker==null || broker<=0 || !actor.equals(row.owner())
                || !broker.equals(row.broker()) || !AuthzRequestScope.hasOperation("customer.inquiry.write.own")) return;
        final com.bkanent.common.authz.RequestBinding binding;
        try {
            binding=AuthzRequestScope.requireOriginalIngress().binding();
        } catch (AuthzException unsigned) {
            if (unsigned.code()!=AuthzErrorCode.PERMISSION_DENIED) throw unsigned;
            return;
        }
        if (!"gateway".equals(binding.callerService()) || !"customer-service".equals(binding.audience())
                || !"POST".equals(binding.method()) || !binding.query().isEmpty()
                || !("/customers/" + row.customerId() + "/inquiries").equals(binding.targetPath())) return;
        // 原创建回执不可变；此处只读匹配并继续持有咨询行锁，避免锁顺序反转。
        boolean original = jdbc.query("""
                SELECT request_id FROM customer_inquiry_command_receipt
                WHERE actor_user_id=? AND inquiry_id=? AND request_id=?
                  AND operation='customer.inquiry.create' AND status='COMPLETED'
                """, r -> r.next() && observation.createKey().equals(r.getString(1)),
                actor,row.inquiryId(),observation.createKey());
        if (!original) return;
        jdbc.update("""
                INSERT INTO customer_inquiry_verification_origin(inquiry_id,generation,company_id,actor_user_id,
                    responsible_broker_id,listing_id,business_status,previous_version,previous_checked_at,observed_version,
                    verification_request_sha256,verification_result_sha256,ingress_body_sha256,signed_scope_sha256,occurred_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,row.inquiryId(),row.generation(),company,actor,broker,row.listingId(),row.status(),row.version(),
                row.checkedAt(),observation.version(),digest(observation.requestId()),
                digest(observation.requestId()+"\n"+row.listingId()+"\nACCESSIBLE\n"+observation.listingStatus()+"\n"+observation.version()),
                binding.bodyHash(),AuthzCanonicalHash.signedResponseHash(auth),Instant.now().toEpochMilli());
        AuthzRequestScope.requireOperation("customer.inquiry.write.own");
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("咨询核验摘要不可用", unavailable);
        }
    }

    public record Observation(String createKey,String requestId,String listingStatus,String version) { }

    private static void authorize(Claim row) {
        if (AuthzRequestScope.present()) {
            AuthzRequestScope.requireUserOrLegacyBrokerOwnership(row.owner(),row.broker(),
                    "customer.inquiry.write.own","customer.inquiry.write.all");
        }
    }

    private Claim lock(long id) {
        return jdbc.query("""
                SELECT id,customer_id,listing_id,owner_user_id,broker_id,status,validation_state,
                    checked_listing_version,checked_at,verification_generation
                FROM customer_listing_inquiry WHERE id=? AND deleted=0 FOR UPDATE
                """, (r,n) -> new Claim(r.getLong(1),r.getLong(2),r.getLong(3),r.getObject(4,Long.class),r.getObject(5,Long.class),
                r.getString(6),r.getString(7),r.getString(8),r.getObject(9,LocalDateTime.class),r.getLong(10)),id)
                .stream().findFirst().orElse(null);
    }

    public record Claim(long inquiryId,long customerId,long listingId,Long owner,Long broker,String status,
                        String validation,String version,LocalDateTime checkedAt,long generation) {
        boolean closed() { return "CLOSED".equals(status); }
        Claim next() { return new Claim(inquiryId,customerId,listingId,owner,broker,status,validation,version,checkedAt,generation+1); }
    }

    public record Change(String validation,String version,LocalDateTime checkedAt) {
        public Change { Objects.requireNonNull(validation); }
    }
}
