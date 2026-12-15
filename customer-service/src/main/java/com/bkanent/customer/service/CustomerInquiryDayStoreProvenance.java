package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.CustomerInquiryDayStoreReceipt;
import com.bkanent.common.authz.RequestBinding;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;

/** 新建本人咨询原作业门店，不复用挂牌票、不补写旧咨询。 */
public final class CustomerInquiryDayStoreProvenance {
    private final JdbcTemplate jdbc;
    private final Source source;
    private final String keyId;
    private final PrivateKey customerKey;
    private final Map<String, PublicKey> receiptKeys;
    private final Clock clock;
    private final TransactionTemplate outsideWrites;
    private final SecureRandom random = new SecureRandom();

    public CustomerInquiryDayStoreProvenance(JdbcTemplate jdbc, Source source, String keyId, PrivateKey customerKey,
            Map<String, PublicKey> receiptKeys, Clock clock, PlatformTransactionManager tx) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.source = Objects.requireNonNull(source);
        this.keyId = Objects.requireNonNull(keyId);
        this.customerKey = Objects.requireNonNull(customerKey);
        this.receiptKeys = Map.copyOf(receiptKeys);
        if (this.receiptKeys.isEmpty()) throw new IllegalArgumentException("缺少咨询门店凭据公钥");
        this.clock = Objects.requireNonNull(clock);
        outsideWrites=new TransactionTemplate(Objects.requireNonNull(tx));
        outsideWrites.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    public Prepared prepare(CustomerInquiryDayStoreReceipt.Target target) {
        // 挂起本域只读预查事务，完成远程短票后再抢原客户行和落地。
        return Objects.requireNonNull(outsideWrites.execute(ignored -> prepareOutsideTransaction(target)));
    }

    private Prepared prepareOutsideTransaction(CustomerInquiryDayStoreReceipt.Target target) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("门店核实不得在写事务内");
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        CustomerInquiryDayStoreReceipt.requireOriginal(target, authorization, original.binding(), original.credentialDigest(), now);
        long second = now.getEpochSecond();
        long until = Math.min(second + 5, Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(authorization.context(), authorization.snapshot(), authorization.freshness())));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] fresh = new byte[32];
        random.nextBytes(fresh);
        var proof = AuthzSignature.sign(new CallerProof(CustomerInquiryDayStoreReceipt.CALLER, "auth-service",
                AuthzRpcOperation.CHECK_CUSTOMER_INQUIRY_DAY_STORE, UUID.randomUUID().toString(),
                CustomerInquiryDayStoreReceipt.callerHash(target, authorization, original.binding()), Base64.getUrlEncoder().withoutPadding().encodeToString(fresh),
                second, until, com.bkanent.common.authz.AuthzContract.ALGORITHM, keyId, null), customerKey);
        final CustomerInquiryDayStoreReceipt ticket;
        try {
            ticket = source.check(target, original.binding(), original.credentialDigest(), authorization, proof);
        } catch (AuthzException refused) {
            throw refused;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        if (ticket == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        ticket.verify(target, authorization, original.binding(), original.credentialDigest(), proof, receiptKeys, clock.instant());
        return new Prepared(ticket, proof);
    }

    public void requireOwnerUnderLock(long customer,long actor,long broker) {
        requireTransaction();
        var rows=jdbc.query("""
                SELECT id FROM customer_profile WHERE id=? AND owner_user_id=? AND broker_id=?
                    AND profile_type='CUSTOMER' AND deleted=0 FOR UPDATE
                """,(r,n)->r.getLong(1),customer,actor,broker);
        if (rows.size()!=1) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }

    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("咨询与原门店来源必须同一个 Customer 事务");
        }
    }

    public void recordInInquiry(Prepared prepared,CustomerInquiryDayStoreReceipt.Target target,long inquiry,long actor,long broker,
            String command) {
        requireTransaction();
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        var ticket = prepared.receipt;
        // 事务提交前再验同一请求和签过的事实；只存摘要，不持久化短票、凭据或签名会话。
        CustomerInquiryDayStoreReceipt.requireOriginal(target, authorization, original.binding(), original.credentialDigest(), now);
        ticket.verify(target, authorization, original.binding(), original.credentialDigest(), prepared.proof, receiptKeys, now);
        // 当前证件若已有明确门店，必须等于办理实店，不能用历史归属满足当前范围。
        Long signedStore = AuthzRequestScope.businessIdentity("STORE");
        if ((signedStore != null && signedStore != ticket.current().business())
                || actor != ticket.actor() || broker != ticket.broker() || inquiry <= 0) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        var attributed = ticket.attributed();
        var current = ticket.current();
        jdbc.update("""
                INSERT INTO customer_inquiry_day_store_origin
                    (inquiry_id,listing_id,listing_version,command_digest,business_date,company_id,actor_user_id,broker_id,
                     attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
                     current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
                     command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, inquiry, target.listing(), target.listingVersion(), target.commandDigest(), java.sql.Date.valueOf(ticket.day()), ticket.company(), actor, broker,
                attributed.membership(), attributed.organization(), attributed.business(), attributed.mappingVersion(),
                current.membership(), current.organization(), current.business(), current.mappingVersion(),
                command, ticket.requestHash(), original.binding().bodyHash(),
                AuthzCanonicalHash.bodyHash(ticket.signature().getBytes(StandardCharsets.US_ASCII)), ticket.issuedAt());
        // 写入若被数据库拖过截止，整个登记事务仍回滚；这不是 Auth 跨库提交锁。
        ticket.verify(target, authorization, original.binding(), original.credentialDigest(), prepared.proof, receiptKeys, clock.instant());
    }

    public static final class Prepared {
        private final CustomerInquiryDayStoreReceipt receipt;
        private final CallerProof proof;

        private Prepared(CustomerInquiryDayStoreReceipt receipt, CallerProof proof) {
            this.receipt = receipt;
            this.proof = proof;
        }
    }

    @FunctionalInterface
    public interface Source {
        CustomerInquiryDayStoreReceipt check(CustomerInquiryDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof);
    }
}
