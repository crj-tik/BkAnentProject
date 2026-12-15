package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzRequestScope;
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
            if (jdbc.update("UPDATE customer_listing_inquiry SET verification_generation=?,updated_at=updated_at WHERE id=?",
                    row.generation()+1, inquiryId) != 1) throw new IllegalStateException("咨询复查代次无法更新");
            return row.next();
        });
    }

    public boolean apply(Claim claim, Change change) {
        return Boolean.TRUE.equals(writes.execute(ignored -> {
            var current = lock(claim.inquiryId());
            // 不同代次、业务状态、归属、咨询或核验版任意漂移，迟到回包不可写入。
            if (!claim.equals(current) || current.closed()) return false;
            authorize(current);
            if (Objects.equals(current.validation(),change.validation()) && Objects.equals(current.version(),change.version())
                    && Objects.equals(current.checkedAt(),change.checkedAt())) return false;
            return jdbc.update("""
                    UPDATE customer_listing_inquiry
                    SET validation_state=?, checked_listing_version=?, checked_at=?
                    WHERE id=? AND verification_generation=? AND status<>'CLOSED' AND deleted=0
                    """, change.validation(), change.version(), change.checkedAt(), current.inquiryId(), current.generation()) == 1;
        }));
    }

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
