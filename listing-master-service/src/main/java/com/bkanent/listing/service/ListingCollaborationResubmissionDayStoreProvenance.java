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
import com.bkanent.common.authz.ListingCollaborationResubmissionDayStoreReceipt;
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

/** 双经纪当前独立退回后重提的原作业门店；不能借首次登记或单经纪凭据。 */
public final class ListingCollaborationResubmissionDayStoreProvenance {
    private final JdbcTemplate jdbc;
    private final Source source;
    private final String keyId;
    private final PrivateKey listingKey;
    private final Map<String, PublicKey> receiptKeys;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public ListingCollaborationResubmissionDayStoreProvenance(JdbcTemplate jdbc, Source source, String keyId, PrivateKey listingKey,
            Map<String, PublicKey> receiptKeys, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.source = Objects.requireNonNull(source);
        this.keyId = Objects.requireNonNull(keyId);
        this.listingKey = Objects.requireNonNull(listingKey);
        this.receiptKeys = Map.copyOf(receiptKeys);
        if (this.receiptKeys.isEmpty()) throw new IllegalArgumentException("缺少双经纪签约重提日来源公钥");
        this.clock = Objects.requireNonNull(clock);
    }

    public Prepared prepare(ListingCollaborationResubmissionDayStoreReceipt.Target target) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("门店核实不得在写事务内");
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        ListingCollaborationResubmissionDayStoreReceipt.requireOriginal(target, authorization, original.binding(), original.credentialDigest(), now);
        long second = now.getEpochSecond();
        long until = Math.min(second + 5, Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(authorization.context(), authorization.snapshot(), authorization.freshness())));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] fresh = new byte[32];
        random.nextBytes(fresh);
        var proof = AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service",
                AuthzRpcOperation.CHECK_LISTING_COLLABORATION_RESUBMISSION_DAY_STORE, UUID.randomUUID().toString(),
                ListingCollaborationResubmissionDayStoreReceipt.callerHash(target, authorization, original.binding()), Base64.getUrlEncoder().withoutPadding().encodeToString(fresh),
                second, until, com.bkanent.common.authz.AuthzContract.ALGORITHM, keyId, null), listingKey);
        final ListingCollaborationResubmissionDayStoreReceipt ticket;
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

    public void recordInRevision(Prepared prepared, ListingCollaborationResubmissionDayStoreReceipt.Target target,
            long actor, long broker, long company, String command) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("门店来源必须和本次重提修订、确切原主位事务一致");
        }
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        var ticket = prepared.receipt;
        // 事务提交前再验同一请求和签过的事实；只存摘要，不持久化短票、凭据或签名会话。
        ListingCollaborationResubmissionDayStoreReceipt.requireOriginal(target, authorization, original.binding(), original.credentialDigest(), now);
        ticket.verify(target, authorization, original.binding(), original.credentialDigest(), prepared.proof, receiptKeys, now);
        // 当前证件若已有明确门店，必须等于办理实店，不能用历史归属满足当前范围。
        Long signedStore = AuthzRequestScope.businessIdentity("STORE");
        if ((signedStore != null && signedStore != ticket.current().business())
                || actor != ticket.actor() || broker != ticket.broker() || company != ticket.company()) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        var attributed = ticket.attributed();
        var current = ticket.current();
        jdbc.update("""
                INSERT INTO listing_signing_collab_resubmission_day_store_origin
                    (signing_id,revision_after,event_id,hold_id,listing_id,listing_version,collaboration_id,proposal_id,proposal_version,proposal_digest,return_id,return_revision,return_digest,prior_revision,prior_listing_version,prior_digest,revision_digest,party_proof_digest,business_date,company_id,actor_user_id,broker_id,
                     attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
                     current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
                     command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, target.signing().toString(), target.revision(), target.event().toString(), target.hold().toString(),
                target.listing(), target.version(), target.collaboration().toString(), target.proposal().toString(),
                target.proposalVersion(), target.proposalDigest(), target.returnId().toString(), target.returnRevision(), target.returnDigest(),
                target.priorRevision(), target.priorListingVersion(), target.priorDigest(), target.revisionDigest(), target.partyProofDigest(),
                java.sql.Date.valueOf(ticket.day()), ticket.company(), actor, broker,
                attributed.membership(), attributed.organization(), attributed.business(), attributed.mappingVersion(),
                current.membership(), current.organization(), current.business(), current.mappingVersion(),
                command, ticket.requestHash(), original.binding().bodyHash(),
                AuthzCanonicalHash.bodyHash(ticket.signature().getBytes(StandardCharsets.US_ASCII)), ticket.issuedAt());
        // 写入若被数据库拖过截止，整个登记事务仍回滚；这不是 Auth 跨库提交锁。
        ticket.verify(target, authorization, original.binding(), original.credentialDigest(), prepared.proof, receiptKeys, clock.instant());
    }

    /** 佣金冻结/金额版本实际落库后的最终守门；仅本地重验本事务原签短票，不重新向 Auth 申请。 */
    public void requireCurrent(Prepared prepared, ListingCollaborationResubmissionDayStoreReceipt.Target target) {
        if (prepared == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("最终日店短票必须在原签约事务内验核");
        }
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        prepared.receipt.verify(target, authorization, original.binding(), original.credentialDigest(),
                prepared.proof, receiptKeys, clock.instant());
    }

    public static final class Prepared {
        private final ListingCollaborationResubmissionDayStoreReceipt receipt;
        private final CallerProof proof;

        private Prepared(ListingCollaborationResubmissionDayStoreReceipt receipt, CallerProof proof) {
            this.receipt = receipt;
            this.proof = proof;
        }
    }

    @FunctionalInterface
    public interface Source {
        ListingCollaborationResubmissionDayStoreReceipt check(ListingCollaborationResubmissionDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof);
    }
}
