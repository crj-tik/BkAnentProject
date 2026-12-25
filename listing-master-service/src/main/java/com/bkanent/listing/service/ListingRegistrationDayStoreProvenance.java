package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.ListingRegistrationStoreReceipt;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt;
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

/** 登记专属的一次性远端核实和本地留痕。不按当前人事目录补写旧房源。 */
public final class ListingRegistrationDayStoreProvenance {
    private final JdbcTemplate jdbc;
    private final Source source;
    private final String keyId;
    private final PrivateKey listingKey;
    private final Map<String, PublicKey> receiptKeys;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public ListingRegistrationDayStoreProvenance(JdbcTemplate jdbc, Source source, String keyId, PrivateKey listingKey,
            Map<String, PublicKey> receiptKeys, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.source = Objects.requireNonNull(source);
        this.keyId = Objects.requireNonNull(keyId);
        this.listingKey = Objects.requireNonNull(listingKey);
        this.receiptKeys = Map.copyOf(receiptKeys);
        if (this.receiptKeys.isEmpty()) throw new IllegalArgumentException("缺少挂牌门店凭据公钥");
        this.clock = Objects.requireNonNull(clock);
    }

    public Prepared prepare() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("门店核实不得在写事务内");
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        ListingRegistrationStoreReceipt.requireOriginal(authorization, original.binding(), original.credentialDigest(), now);
        long second = now.getEpochSecond();
        long until = Math.min(second + 5, Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(authorization.context(), authorization.snapshot(), authorization.freshness())));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] fresh = new byte[32];
        random.nextBytes(fresh);
        var proof = AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service",
                AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE, UUID.randomUUID().toString(),
                ListingRegistrationDayStoreReceipt.callerHash(authorization, original.binding()), Base64.getUrlEncoder().withoutPadding().encodeToString(fresh),
                second, until, com.bkanent.common.authz.AuthzContract.ALGORITHM, keyId, null), listingKey);
        final ListingRegistrationDayStoreReceipt ticket;
        try {
            ticket = source.check(original.binding(), original.credentialDigest(), authorization, proof);
        } catch (AuthzException refused) {
            throw refused;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        if (ticket == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        ticket.verify(authorization, original.binding(), original.credentialDigest(), proof, receiptKeys, clock.instant());
        return new Prepared(ticket, proof);
    }

    /** 首次归属使用同一原申请已核实的自然日门店，当前操作范围仍独立核对。 */
    public long attributedStoreForRegistration(Prepared prepared) {
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        var ticket = prepared.receipt;
        ListingRegistrationStoreReceipt.requireOriginal(authorization, original.binding(), original.credentialDigest(), now);
        ticket.verify(authorization, original.binding(), original.credentialDigest(), prepared.proof, receiptKeys, now);
        requireCurrentStore(ticket);
        return ticket.attributed().organization();
    }

    private static void requireCurrentStore(ListingRegistrationDayStoreReceipt ticket) {
        Long signedStore = AuthzRequestScope.businessIdentity("STORE");
        Long signedOrgStore = AuthzRequestScope.requireCurrent().context().orgStoreId();
        if ((signedStore != null && signedStore != ticket.current().business())
                || (signedOrgStore != null && signedOrgStore != ticket.current().organization())) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    public void recordInRegistration(Prepared prepared, long listing, long version, long actor, long broker,
            String command, byte[] commandHash) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("门店来源必须和原挂牌登记同事务");
        }
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        var ticket = prepared.receipt;
        // 事务提交前再验同一请求和签过的事实；只存摘要，不持久化短票、凭据或签名会话。
        ListingRegistrationStoreReceipt.requireOriginal(authorization, original.binding(), original.credentialDigest(), now);
        ticket.verify(authorization, original.binding(), original.credentialDigest(), prepared.proof, receiptKeys, now);
        // 当前证件若已有明确门店，必须等于办理实店，不能用历史归属满足当前范围。
        requireCurrentStore(ticket);
        if (actor != ticket.actor() || broker != ticket.broker() || listing <= 0 || version != 0
                || commandHash == null || commandHash.length != 32) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        var attributed = ticket.attributed();
        var current = ticket.current();
        jdbc.update("""
                INSERT INTO listing_registration_day_store_origin
                    (listing_id,listing_version,business_date,company_id,actor_user_id,broker_id,
                     attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
                     current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
                     command_id,command_hash,ingress_body_hash,receipt_digest,verified_at_epoch)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, listing, version, java.sql.Date.valueOf(ticket.day()), ticket.company(), actor, broker,
                attributed.membership(), attributed.organization(), attributed.business(), attributed.mappingVersion(),
                current.membership(), current.organization(), current.business(), current.mappingVersion(),
                command, commandHash, original.binding().bodyHash(),
                AuthzCanonicalHash.bodyHash(ticket.signature().getBytes(StandardCharsets.US_ASCII)), ticket.issuedAt());
        // 写入若被数据库拖过截止，整个登记事务仍回滚；这不是 Auth 跨库提交锁。
        ticket.verify(authorization, original.binding(), original.credentialDigest(), prepared.proof, receiptKeys, clock.instant());
    }

    public static final class Prepared {
        private final ListingRegistrationDayStoreReceipt receipt;
        private final CallerProof proof;

        private Prepared(ListingRegistrationDayStoreReceipt receipt, CallerProof proof) {
            this.receipt = receipt;
            this.proof = proof;
        }
    }

    @FunctionalInterface
    public interface Source {
        ListingRegistrationDayStoreReceipt check(RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof);
    }
}
