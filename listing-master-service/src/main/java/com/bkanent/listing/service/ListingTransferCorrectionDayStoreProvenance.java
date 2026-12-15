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
import com.bkanent.common.authz.ListingTransferCorrectionDayStoreReceipt;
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

/** 退回过户材料补正原作业门店；不等于审核退回、主动补件或交接权限。 */
public final class ListingTransferCorrectionDayStoreProvenance {
    private final JdbcTemplate jdbc;
    private final Source source;
    private final String keyId;
    private final PrivateKey listingKey;
    private final Map<String, PublicKey> receiptKeys;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public ListingTransferCorrectionDayStoreProvenance(JdbcTemplate jdbc, Source source, String keyId, PrivateKey listingKey,
            Map<String, PublicKey> receiptKeys, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.source = Objects.requireNonNull(source);
        this.keyId = Objects.requireNonNull(keyId);
        this.listingKey = Objects.requireNonNull(listingKey);
        this.receiptKeys = Map.copyOf(receiptKeys);
        if (this.receiptKeys.isEmpty()) throw new IllegalArgumentException("缺少退回过户材料补正门店凭据公钥");
        this.clock = Objects.requireNonNull(clock);
    }

    public Prepared prepare(ListingTransferCorrectionDayStoreReceipt.Target target) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("门店核实不得在写事务内");
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        ListingTransferCorrectionDayStoreReceipt.requireOriginal(target, authorization, original.binding(), original.credentialDigest(), now);
        long second = now.getEpochSecond();
        long until = Math.min(second + 5, Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(authorization.context(), authorization.snapshot(), authorization.freshness())));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] fresh = new byte[32];
        random.nextBytes(fresh);
        var proof = AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service",
                AuthzRpcOperation.CHECK_LISTING_TRANSFER_CORRECTION_DAY_STORE, UUID.randomUUID().toString(),
                ListingTransferCorrectionDayStoreReceipt.callerHash(target, authorization, original.binding()), Base64.getUrlEncoder().withoutPadding().encodeToString(fresh),
                second, until, com.bkanent.common.authz.AuthzContract.ALGORITHM, keyId, null), listingKey);
        final ListingTransferCorrectionDayStoreReceipt ticket;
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

    public void recordInSubmission(Prepared prepared, ListingTransferCorrectionDayStoreReceipt.Target target,
            long actor, long broker, long company, String command) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("门店来源必须和退回过户材料补正同事务");
        }
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        var ticket = prepared.receipt;
        // 事务提交前再验同一请求和签过的事实；只存摘要，不持久化短票、凭据或签名会话。
        ListingTransferCorrectionDayStoreReceipt.requireOriginal(target, authorization, original.binding(), original.credentialDigest(), now);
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
                INSERT INTO listing_transfer_correction_day_store_origin
                    (submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,material_digest,return_id,returned_submission_id,returned_evidence_revision,returned_material_digest,business_date,company_id,actor_user_id,broker_id,
                     attributed_membership_id,attributed_store_org_id,attributed_store_business_id,attributed_mapping_version,
                     current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,
                     command_id,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, target.submission().toString(), target.listing(), target.signing().toString(), target.approval().toString(),
                target.hold().toString(), target.registrationRevision(), target.evidenceRevision(), target.materialDigest(),
                target.returnId().toString(), target.returnedSubmission().toString(), target.returnedEvidenceRevision(), target.returnedMaterialDigest(),
                java.sql.Date.valueOf(ticket.day()), ticket.company(), actor, broker,
                attributed.membership(), attributed.organization(), attributed.business(), attributed.mappingVersion(),
                current.membership(), current.organization(), current.business(), current.mappingVersion(),
                command, ticket.requestHash(), original.binding().bodyHash(),
                AuthzCanonicalHash.bodyHash(ticket.signature().getBytes(StandardCharsets.US_ASCII)), ticket.issuedAt());
        // 写入若被数据库拖过截止，整个登记事务仍回滚；这不是 Auth 跨库提交锁。
        ticket.verify(target, authorization, original.binding(), original.credentialDigest(), prepared.proof, receiptKeys, clock.instant());
    }

    public static final class Prepared {
        private final ListingTransferCorrectionDayStoreReceipt receipt;
        private final CallerProof proof;

        private Prepared(ListingTransferCorrectionDayStoreReceipt receipt, CallerProof proof) {
            this.receipt = receipt;
            this.proof = proof;
        }
    }

    @FunctionalInterface
    public interface Source {
        ListingTransferCorrectionDayStoreReceipt check(ListingTransferCorrectionDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof);
    }
}
