package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.MarketingHandoffOperations;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.marketing.handoff.MarketingHandoffRecoveryInventory.SupplementalReceiptAuthority;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 独立补充清单的收讫，不注册入口、不写旧档、不改变工作处理人或范围。 */
final class MarketingHandoffSupplementalReceipt {
    static final String PATH="/internal/marketing/handoff/customer-supplement-receipt/v1";
    static final String LISTING_PENDING_PATH="/internal/marketing/handoff/listing-pending-signing-supplement-receipt/v1";
    static final String LISTING_PENDING_KIND="LISTING_PENDING_SIGNING";
    static final String LISTING_DRAFT_PATH="/internal/marketing/handoff/listing-unsubmitted-draft-supplement-receipt/v1";
    static final String LISTING_RETURNED_PATH="/internal/marketing/handoff/listing-returned-signing-supplement-receipt/v1";
    static final String LISTING_RETURNED_TRANSFER_PATH="/internal/marketing/handoff/listing-returned-transfer-supplement-receipt/v1";
    static final String LISTING_FORMAL_APPOINTMENT_PATH="/internal/marketing/handoff/listing-formal-appointment-supplement-receipt/v1";
    static final String LISTING_PENDING_TRANSFER_PATH="/internal/marketing/handoff/listing-pending-transfer-supplement-receipt/v1";
    static final String PREPARE_KIND="PREPARE_WAIT";
    private enum Lane {
        PREPARE(MarketingHandoffRecoveryInventory.PREPARE_RECEIPT_PATH,PREPARE_KIND,"marketing-prepare-receipt:v1",
                "marketing_handoff_prepare_supplement_receipt"),
        CUSTOMER(PATH,"CUSTOMER_OPEN_INQUIRY","customer-supplement-receipt-v1","marketing_handoff_customer_supplement_receipt"),
        LISTING_PENDING(LISTING_PENDING_PATH,LISTING_PENDING_KIND,"listing-pending-signing-supplement-receipt-v1",
                "marketing_handoff_listing_supplement_receipt"),
        LISTING_DRAFT(LISTING_DRAFT_PATH,com.bkanent.common.authz.ListingDraftItemsEvidence.KIND,
                "listing-unsubmitted-draft-supplement-receipt-v1","marketing_handoff_listing_supplement_receipt"),
        LISTING_RETURNED(LISTING_RETURNED_PATH,com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_KIND,
                "listing-returned-signing-supplement-receipt-v1","marketing_handoff_listing_supplement_receipt"),
        LISTING_FORMAL_APPOINTMENT(LISTING_FORMAL_APPOINTMENT_PATH,com.bkanent.common.authz.ListingDraftItemsEvidence.FORMAL_APPOINTMENT_KIND,
                "listing-formal-appointment-supplement-receipt-v1","marketing_handoff_listing_supplement_receipt"),
        LISTING_PENDING_TRANSFER(LISTING_PENDING_TRANSFER_PATH,com.bkanent.common.authz.ListingDraftItemsEvidence.PENDING_TRANSFER_KIND,
                "listing-pending-transfer-supplement-receipt-v1","marketing_handoff_listing_supplement_receipt"),
        LISTING_RETURNED_TRANSFER(LISTING_RETURNED_TRANSFER_PATH,com.bkanent.common.authz.ListingDraftItemsEvidence.RETURNED_TRANSFER_KIND,
                "listing-returned-transfer-supplement-receipt-v1","marketing_handoff_listing_supplement_receipt");

        final String path,kind,domain,table;
        Lane(String path,String kind,String domain,String table) {
            this.path=path; this.kind=kind; this.domain=domain; this.table=table;
        }
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate writes;
    private final MarketingHandoffEvidenceLedger ledger;

    MarketingHandoffSupplementalReceipt(JdbcTemplate jdbc,Clock clock) {
        this.jdbc=jdbc;
        this.clock=clock;
        this.ledger=new MarketingHandoffEvidenceLedger(jdbc,clock);
        writes=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        writes.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    }

    Receipt accept(Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        return accept(Lane.CUSTOMER,intent,binding,credentialDigest,reviewer);
    }

    Receipt acceptListingPending(Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        return accept(Lane.LISTING_PENDING,intent,binding,credentialDigest,reviewer);
    }

    Receipt acceptListingDraft(Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        return accept(Lane.LISTING_DRAFT,intent,binding,credentialDigest,reviewer);
    }

    Receipt acceptListingReturned(Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        return accept(Lane.LISTING_RETURNED,intent,binding,credentialDigest,reviewer);
    }

    Receipt acceptListingFormalAppointment(Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        return accept(Lane.LISTING_FORMAL_APPOINTMENT,intent,binding,credentialDigest,reviewer);
    }

    Receipt acceptListingReturnedTransfer(Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        return accept(Lane.LISTING_RETURNED_TRANSFER,intent,binding,credentialDigest,reviewer);
    }

    Receipt acceptListingPendingTransfer(Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        return accept(Lane.LISTING_PENDING_TRANSFER,intent,binding,credentialDigest,reviewer);
    }

    Receipt acceptPrepare(Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        // 此类型的审核回调必须返回本次原签和原计划的专用新挑战；没有回调不写。
        return accept(Lane.PREPARE,intent,binding,credentialDigest,reviewer);
    }

    private Receipt accept(Lane lane,Intent intent,RequestBinding binding,String credentialDigest,Reviewer reviewer) {
        var caller=require(lane,intent,binding,credentialDigest);
        if (reviewer==null) throw unavailable();
        try {
            return writes.execute(tx -> {
                // 独立审核侧必须本次真验原案和源项；客户端的预览字段不是收讫许可。
                var challenge=UUID.randomUUID();
                final SupplementalReceiptAuthority approval;
                try { approval=reviewer.recheck(challenge); }
                catch (AuthzException denied) { throw denied; }
                catch (RuntimeException failed) { throw unavailable(); }
                if (!caller.equals(require(lane,intent,binding,credentialDigest))) throw denied();
                requireIndependentApproval(lane,intent,caller,challenge,approval);
                var digest=AuthzCanonicalHash.bodyHash(intent.body(lane));
                var old=loadReceipt(lane,caller,intent.requestKey());
                Receipt receipt;
                if (old!=null) {
                    if (!digest.equals(old.commandDigest())) throw conflict();
                    receipt=old.receipt();
                } else {
                    receipt=new Receipt(UUID.randomUUID(),clock.instant().truncatedTo(ChronoUnit.SECONDS));
                    appendReceipt(lane,intent,caller,approval,digest,receipt);
                }
                if (!caller.equals(require(lane,intent,binding,credentialDigest))) throw denied();
                requireIndependentApproval(lane,intent,caller,challenge,approval);
                return receipt;
            });
        } catch (DuplicateKeyException duplicate) {
            throw conflict();
        } catch (DataAccessException | TransactionException failed) {
            throw unavailable();
        }
    }

    private Recorded loadReceipt(Lane lane,Caller caller,String key) {
        // 表名与类型只由内部枚举决定，不从收讫人输入读取。
        var where=lane==Lane.CUSTOMER?"":" AND item_kind=?";
        Object[] parameters=lane==Lane.CUSTOMER ? new Object[]{caller.company(),caller.actor(),key}
                : new Object[]{caller.company(),caller.actor(),key,lane.kind};
        return jdbc.query("""
                SELECT command_digest,receipt_ref,received_at FROM %s
                WHERE company_id=? AND receiver_id=? AND request_key=?%s FOR UPDATE
                """.formatted(lane.table,where),(rs,n)->new Recorded(rs.getString(1),new Receipt(UUID.fromString(rs.getString(2)),
                rs.getTimestamp(3).toInstant())),parameters).stream().findFirst().orElse(null);
    }

    private void appendReceipt(Lane lane,Intent intent,Caller caller,SupplementalReceiptAuthority approval,String digest,Receipt receipt) {
        Object[] fields={caller.company(),approval.scope.department(),approval.scope.outgoing(),caller.actor(),approval.scope.reviewer(),
                approval.scope.assignment().toString(),approval.scope.assignmentVersion(),approval.scope.dutyVersion(),approval.scope.archiveVersion(),
                approval.scope.cutDigest(),intent.supplementVersion(),intent.itemRef(),intent.itemVersion(),
                intent.requestKey(),digest,receipt.ref().toString(),Timestamp.from(receipt.receivedAt())};
        if (lane!=Lane.CUSTOMER) {
            fields=java.util.Arrays.copyOf(fields,fields.length+1);
            fields[fields.length-1]=lane.kind;
        }
        jdbc.update("""
                INSERT INTO %s(company_id,department_id,outgoing_id,receiver_id,reviewer_id,assignment_ref,assignment_version,
                    duty_version,archive_version,cut_digest,supplement_version,item_ref,item_version,
                    request_key,command_digest,receipt_ref,received_at%s)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?%s)
                """.formatted(lane.table,lane==Lane.CUSTOMER?"":",item_kind",lane==Lane.CUSTOMER?"":",?"),fields);
    }

    private void requireIndependentApproval(Lane lane,Intent i,Caller caller,UUID challenge,SupplementalReceiptAuthority authority) {
        if (authority==null || !challenge.equals(authority.challenge)
                || clock.instant().getEpochSecond()>=authority.expiresAt) throw denied();
        var a=authority.scope;
        if (!lane.kind.equals(authority.item.kind()) || a.company()!=caller.company() || a.department()!=caller.department() || a.receiver()!=caller.actor()
                || a.reviewer()==caller.actor() || a.reviewer()==a.outgoing() || a.reviewer()==a.assigner()
                || !authority.version.equals(i.supplementVersion())
                || !authority.item.opaqueRef().equals(i.itemRef()) || !authority.item.versionDigest().equals(i.itemVersion())) {
            throw conflict();
        }
        var pair=ledger.findCanonicalPair(caller.company(),a.outgoing()).orElseThrow(MarketingHandoffSupplementalReceipt::denied);
        if (!pair.assignment().key().ref().equals(a.assignment()) || pair.assignment().version()!=a.assignmentVersion()
                || pair.duty().version()!=a.dutyVersion() || pair.subject().receiver()!=caller.actor()
                || pair.subject().broker()!=caller.broker()
                || !ledger.matchesCurrentPair(pair.assignment(),pair.duty(),pair.subject())) throw conflict();
        var cut=jdbc.query("""
                SELECT cut_version,item_hash FROM marketing_handoff_joint_cut
                WHERE assignment_ref=? AND department_id=? ORDER BY cut_version DESC LIMIT 1
                """,(rs,n)->new Cut(rs.getLong(1),rs.getString(2)),a.assignment().toString(),a.department())
                .stream().findFirst().orElseThrow(MarketingHandoffSupplementalReceipt::denied);
        if (cut.version()!=a.archiveVersion() || !cut.digest().equals(a.cutDigest())) throw conflict();
        if (lane==Lane.PREPARE) authority.sourceRecheck.run();
    }

    private Caller require(Lane lane,Intent intent,RequestBinding binding,String credentialDigest) {
        AuthzRequestScope.requireOperation(MarketingHandoffOperations.ACCEPT_WORK_RECEIPT);
        var scope=AuthzRequestScope.requireCurrent().context();
        var company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (intent==null || company==null || company<1
                || binding==null || !"gateway".equals(binding.callerService()) || !"POST".equals(binding.method())
                || !lane.path.equals(binding.originalPath()) || !lane.path.equals(binding.targetPath())
                || !"marketing-content-service".equals(binding.audience()) || !binding.audience().equals(scope.audience())
                || !binding.query().isEmpty() || binding.runId()!=null || binding.sessionId()!=null
                || scope.runId()!=null || scope.sessionId()!=null || !binding.requestId().equals(scope.requestId())
                || !binding.nonce().equals(scope.nonce()) || !binding.policyDigest().equals(scope.policyDigest())
                || !binding.bodyHash().equals(AuthzCanonicalHash.bodyHash(intent.body(lane)))
                || credentialDigest==null || !credentialDigest.matches("[a-f0-9]{64}")
                || !scope.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,binding))
                || clock.instant().getEpochSecond()>=binding.expiresAtEpochSecond()) throw denied();
        return new Caller(company,MarketingHandoffScope.department(),AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity());
    }

    @FunctionalInterface interface Reviewer { SupplementalReceiptAuthority recheck(UUID challenge); }

    record Intent(String supplementVersion,String itemRef,String itemVersion,String requestKey) {
        Intent {
            if (!hash(supplementVersion) || !hash(itemRef) || !hash(itemVersion)
                    || requestKey==null || !requestKey.matches("[A-Za-z0-9._:-]{1,96}")) {
                throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            }
        }
        private static boolean hash(String value) { return value!=null && value.matches("[a-f0-9]{64}"); }
        byte[] body() { return body(Lane.CUSTOMER); }
        byte[] prepareBody() { return body(Lane.PREPARE); }
        byte[] listingPendingBody() { return body(Lane.LISTING_PENDING); }
        byte[] listingDraftBody() { return body(Lane.LISTING_DRAFT); }
        byte[] listingReturnedBody() { return body(Lane.LISTING_RETURNED); }
        byte[] listingFormalAppointmentBody() { return body(Lane.LISTING_FORMAL_APPOINTMENT); }
        byte[] listingPendingTransferBody() { return body(Lane.LISTING_PENDING_TRANSFER); }
        byte[] listingReturnedTransferBody() { return body(Lane.LISTING_RETURNED_TRANSFER); }
        private byte[] body(Lane lane) {
            return String.join("\n",lane.domain,supplementVersion,itemRef,itemVersion,requestKey)
                    .getBytes(StandardCharsets.US_ASCII);
        }
        @Override public String toString() { return "咨询补充事项收讫命令[受限]"; }
    }

    record Receipt(UUID ref,Instant receivedAt) { }
    private record Cut(long version,String digest) { }
    private record Recorded(String commandDigest,Receipt receipt) { }
    private record Caller(long company,long department,long actor,long broker) { }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
