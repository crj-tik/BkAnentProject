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
import com.bkanent.common.authz.ListingViewingAppointmentDayStoreReceipt;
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

/** 本人正式预约的原作业门店；不得借咨询、挂牌、临客预约或旧历史。 */
public final class ListingViewingAppointmentDayStoreProvenance {
    private final JdbcTemplate jdbc;
    private final Source source;
    private final String keyId;
    private final PrivateKey listingKey;
    private final Map<String, PublicKey> receiptKeys;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public ListingViewingAppointmentDayStoreProvenance(JdbcTemplate jdbc, Source source, String keyId, PrivateKey listingKey,
            Map<String, PublicKey> receiptKeys, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.source = Objects.requireNonNull(source);
        this.keyId = Objects.requireNonNull(keyId);
        this.listingKey = Objects.requireNonNull(listingKey);
        this.receiptKeys = Map.copyOf(receiptKeys);
        if (this.receiptKeys.isEmpty()) throw new IllegalArgumentException("缺少正式预约日门店凭据公钥");
        this.clock = Objects.requireNonNull(clock);
    }

    public Prepared prepare(ListingViewingAppointmentDayStoreReceipt.Target target) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("门店核实不得在写事务内");
        var authorization = AuthzRequestScope.requireCurrent();
        var original = AuthzRequestScope.requireOriginalIngress();
        var now = clock.instant();
        ListingViewingAppointmentDayStoreReceipt.requireOriginal(target, authorization, original.binding(), original.credentialDigest(), now);
        long second = now.getEpochSecond();
        long until = Math.min(second + 5, Math.min(original.binding().expiresAtEpochSecond(),
                AuthzDeadlines.effectiveDeadline(authorization.context(), authorization.snapshot(), authorization.freshness())));
        if (until <= second) throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] fresh = new byte[32];
        random.nextBytes(fresh);
        var proof = AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service",
                AuthzRpcOperation.CHECK_LISTING_VIEWING_APPOINTMENT_DAY_STORE, UUID.randomUUID().toString(),
                ListingViewingAppointmentDayStoreReceipt.callerHash(target, authorization, original.binding()), Base64.getUrlEncoder().withoutPadding().encodeToString(fresh),
                second, until, com.bkanent.common.authz.AuthzContract.ALGORITHM, keyId, null), listingKey);
        final ListingViewingAppointmentDayStoreReceipt ticket;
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

    public void recordInAppointment(Prepared prepared, ListingViewingAppointmentDayStoreReceipt.Target target,
            String appointmentId,long actor,long broker) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource()))) {
            throw new IllegalStateException("原门店证据必须与同一正式预约在同一事务写入");
        }
        var auth=AuthzRequestScope.requireCurrent();
        var original=AuthzRequestScope.requireOriginalIngress();
        var ticket=prepared.receipt;
        ticket.verify(target,auth,original.binding(),original.credentialDigest(),prepared.proof,receiptKeys,clock.instant());
        // 即时办理真店与原归属日店各自存证，历史店不授操作权。
        if (appointmentId==null || actor!=ticket.actor() || broker!=ticket.broker()
                || !Long.valueOf(ticket.current().business()).equals(AuthzRequestScope.businessIdentity("STORE"))
                || !Long.valueOf(ticket.current().organization()).equals(AuthzRequestScope.businessIdentity(
                        com.bkanent.common.authz.AuthzContract.ORG_STORE_IDENTITY))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        var attributed=ticket.attributed();
        var current=ticket.current();
        jdbc.update("""
                INSERT INTO listing_viewing_appointment_day_store_origin
                    (appointment_id,listing_id,listing_version,inquiry_id,planned_ms,command_id,command_digest,customer_evidence_digest,
                     business_date,company_id,actor_user_id,broker_id,attributed_membership_id,attributed_store_org_id,
                     attributed_store_business_id,attributed_mapping_version,current_membership_id,current_store_org_id,
                     current_store_business_id,current_mapping_version,operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, appointmentId,target.listing(),target.version(),target.inquiry(),target.plannedMs(),target.command(),
                target.commandHash(),target.customerEvidenceHash(),java.sql.Date.valueOf(ticket.day()),ticket.company(),actor,broker,
                attributed.membership(),attributed.organization(),attributed.business(),attributed.mappingVersion(),
                current.membership(),current.organization(),current.business(),current.mappingVersion(),ticket.requestHash(),
                original.binding().bodyHash(),AuthzCanonicalHash.bodyHash(ticket.signature().getBytes(StandardCharsets.US_ASCII)),ticket.issuedAt());
        // 事务实际写入超出票的有效期，整个预约和证据整体回滚。
        ticket.verify(target,auth,original.binding(),original.credentialDigest(),prepared.proof,receiptKeys,clock.instant());
    }

    public static final class Prepared {
        private final ListingViewingAppointmentDayStoreReceipt receipt;
        private final CallerProof proof;

        private Prepared(ListingViewingAppointmentDayStoreReceipt receipt, CallerProof proof) {
            this.receipt = receipt;
            this.proof = proof;
        }
    }

    @FunctionalInterface
    public interface Source {
        ListingViewingAppointmentDayStoreReceipt check(ListingViewingAppointmentDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof);
    }
}
