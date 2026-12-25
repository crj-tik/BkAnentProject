package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.ListingOwnerBindingVerifyRequest;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import com.bkanent.listing.model.ListingOwnerConfirmRequest;
import com.bkanent.listing.rag.ListingRagOutbox;
import com.bkanent.listing.service.ListingDelistService.ManagedDraft;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.bkanent.listing.service.ListingDelistConflict.*;

/** 维护原房源的关联和当周期证据，不提交上架申请。 */
@Service
public class ListingOwnerBindingService {
    private static final String OPERATION = ListingOwnerBindingVerifyRequest.OPERATION;
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate read;
    private final TransactionTemplate write;
    private final ListingDelistService delists;
    private final ListingRagOutbox outbox;
    private final CustomerProfileVerifyClient customers;

    public ListingOwnerBindingService(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                      ListingDelistService delists, ListingRagOutbox outbox,
                                      CustomerProfileVerifyClient customers) {
        this.jdbc = jdbc;
        this.delists = delists;
        this.outbox = outbox;
        this.customers = customers;
        this.read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.write = new TransactionTemplate(transactions);
    }

    public Receipt bind(long listingId, ListingOwnerConfirmRequest request) {
        if (request == null || request.ownerCustomerId() == null || request.ownerCustomerId() <= 0) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "ownerCustomerId");
        }
        return change(listingId, request);
    }

    public Receipt unbind(long listingId, String requestId, Long expectedVersion, Long expectedDelistRecordId) {
        return change(listingId, new ListingOwnerConfirmRequest(requestId, expectedVersion, expectedDelistRecordId, null));
    }

    private Receipt change(long id, ListingOwnerConfirmRequest request) {
        AuthzRequestScope.requireOperation(OPERATION);
        validate(id, request);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Owner association commands require a non-transactional caller");
        }
        long actor = AuthzRequestScope.actorId();
        var prepared = read.execute(tx -> {
            delists.requireOwnedListing(id, OPERATION, false);
            Receipt previous = replay(id, actor, request);
            if (previous != null) return new Preparation(previous, null,null);
            var draft = delists.readDraftFacts(id, OPERATION);
            requireEditable(draft, request);
            return new Preparation(null,draft,physical(id));
        });
        if (prepared.replay() != null) return prepared.replay();

        // Customer 核验在事务和房源锁外。解除关联无需读取外域档案。
        Long owner = request.ownerCustomerId();
        boolean canFirst=owner!=null&&prepared.physical().key()!=null&&prepared.physical().firstActor()==null;
        String facts=canFirst?bindingFacts(id,request,prepared.physical().key()):null;
        var formal=canFirst?customers.verifyFormalOwner(OPERATION,request.requestId(),facts,id,request.expectedVersion(),
                owner,ListingSellerAttribution.company()):null;
        if(canFirst&&formal==null) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
        long proofExpiry=owner==null?Long.MAX_VALUE:canFirst?formal.expiresAt():
                customers.verifyForListingOwnerBinding(id,request.expectedVersion(),owner,request.requestId());
        try {
            return write.execute(tx -> {
                outbox.lock(id);
                delists.requireOwnedListing(id, OPERATION, true);
                Receipt previous = replay(id, actor, request);
                if (previous != null) return previous;
                var draft = delists.readDraftFacts(id, OPERATION);
                requireEditable(draft, request);
                if (!draft.equals(prepared.draft())||!physical(id).equals(prepared.physical())) throw LISTING_VERSION_CONFLICT.failure();
                requireLiveProof(proofExpiry);
                Receipt receipt = save(id, actor, draft, request);
                if(formal!=null&&formal.attestationRef()!=null)
                    ListingSellerAttribution.appendFirst(jdbc,id,Long.parseLong(receipt.resultingVersion()),prepared.physical().key(),owner,formal,facts);
                outbox.publishCurrent(id);
                requireLiveProof(proofExpiry);
                return receipt;
            });
        } catch (DuplicateKeyException duplicate) {
            // 另一个房源也可能抢到相同的操作者/请求键，从回滚后的新快照判定重放或冲突。
            return read.execute(tx -> {
                delists.requireOwnedListing(id, OPERATION, false);
                Receipt previous = replay(id, actor, request);
                if (previous != null) return previous;
                throw duplicate;
            });
        }
    }

    private ListingHrAppointmentParentFence hrParentFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrParentFence(ListingHrAppointmentParentFence gate){hrParentFence=gate;}

    private Receipt save(long id, long actor, ManagedDraft draft, ListingOwnerConfirmRequest request) {
        long version = draft.version() + 1L;
        Long before = draft.draft().ownerCustomerId();
        String changeId = UUID.randomUUID().toString();
        if(hrParentFence!=null)hrParentFence.requireUnreserved(id);
        int updated = jdbc.update("""
                UPDATE listing_info SET owner_customer_id=?,version=?,updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND deleted=0 AND version=? AND status=?
                """, request.ownerCustomerId(), version, id, draft.version(), draft.status());
        if (updated != 1) throw LISTING_VERSION_CONFLICT.failure();
        jdbc.update("""
                INSERT INTO listing_owner_binding_change
                  (id,actor_user_id,request_id,listing_id,delist_record_id,previous_owner_customer_id,
                   owner_customer_id,listing_status,expected_version,resulting_version,decided_at,incomparable_delist_record_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, changeId, actor, request.requestId(), id, draft.relistCycleAvailable() ? request.expectedDelistRecordId() : null, before,
                request.ownerCustomerId(), draft.status(), draft.version(), version, Timestamp.from(Instant.now()),
                draft.relistCycleAvailable() ? null : request.expectedDelistRecordId());
        return new Receipt(Long.toString(id), request.requestId(), changeId, decimal(request.expectedDelistRecordId()),
                decimal(before), decimal(request.ownerCustomerId()), draft.status(), Long.toString(version));
    }

    private Receipt replay(long id, long actor, ListingOwnerConfirmRequest request) {
        return jdbc.query("""
                SELECT id,listing_id,COALESCE(delist_record_id,incomparable_delist_record_id) AS delist_record_id,
                       previous_owner_customer_id,owner_customer_id,
                       listing_status,expected_version,resulting_version
                FROM listing_owner_binding_change WHERE actor_user_id=? AND request_id=?
                """, rs -> {
            if (!rs.next()) return null;
            Long cycle = rs.getObject("delist_record_id", Long.class);
            Long owner = rs.getObject("owner_customer_id", Long.class);
            if (id != rs.getLong("listing_id") || !Objects.equals(request.expectedDelistRecordId(), cycle)
                    || !Objects.equals(request.ownerCustomerId(), owner)
                    || request.expectedVersion() != rs.getLong("expected_version")) {
                throw REQUEST_ID_CONFLICT.failure();
            }
            return new Receipt(Long.toString(id), request.requestId(), rs.getString("id"), decimal(cycle),
                    decimal(rs.getObject("previous_owner_customer_id", Long.class)), decimal(owner),
                    rs.getString("listing_status"), Long.toString(rs.getLong("resulting_version")));
        }, actor, request.requestId());
    }

    private static void validate(long id, ListingOwnerConfirmRequest request) {
        if (id <= 0) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "listingId");
        if (request.requestId() == null || !REQUEST_ID.matcher(request.requestId()).matches()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "requestId");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 0 || request.expectedVersion() == Long.MAX_VALUE) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "expectedVersion");
        }
        if (request.expectedDelistRecordId() != null && request.expectedDelistRecordId() <= 0) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "expectedDelistRecordId");
        }
    }

    private static void requireEditable(ManagedDraft draft, ListingOwnerConfirmRequest request) {
        if ("ON_SALE".equals(draft.status())) throw OWNER_CHANGE_REQUIRES_DELIST.failure();
        if (!"PENDING_REVIEW".equals(draft.status()) && !"OFFLINE".equals(draft.status())) {
            throw OWNER_CHANGE_NOT_ALLOWED.failure();
        }
        if (!request.expectedVersion().equals(draft.version())) throw LISTING_VERSION_CONFLICT.failure();
        if (!Objects.equals(request.expectedDelistRecordId(), draft.currentDelistRecordId())) {
            throw DELIST_CYCLE_CONFLICT.failure();
        }
        boolean firstDraft = draft.lastSaleRecordId() == null && "NO_DELIST_RECORDED".equals(draft.snapshot().status());
        // 历史缺失的已下架草稿可依据现在真实存在的 Customer 档案补关联，仍不产生上架申请。
        if (!firstDraft && !"OFFLINE".equals(draft.status())) throw HISTORY_INSUFFICIENT.failure();
    }

    private static void requireLiveProof(long proofExpiry) {
        AuthzRequestScope.requireOperation(OPERATION);
        if (proofExpiry <= Instant.now().getEpochSecond()) throw OWNER_VERIFICATION_EXPIRED.failure();
    }

    private static String decimal(Long value) {
        return value == null ? null : value.toString();
    }

    private record Physical(String key,Long firstActor){}
    private Physical physical(long id) {
        var rows=jdbc.query("SELECT physical_identity_key,seller_first_actor FROM listing_info WHERE id=? AND deleted=0",
                (r,n)->new Physical(r.getString(1),r.getObject(2,Long.class)),id);
        if(rows.size()!=1) throw LISTING_VERSION_CONFLICT.failure();
        return rows.get(0);
    }
    private static String bindingFacts(long id,ListingOwnerConfirmRequest request,String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                ("physical-owner-binding:v1\u001f"+id+"\u001f"+request.expectedVersion()+"\u001f"+
                 request.expectedDelistRecordId()+"\u001f"+request.ownerCustomerId()+"\u001f"+request.requestId()+"\u001f"+key)
                        .getBytes(StandardCharsets.UTF_8)));
        } catch(java.security.NoSuchAlgorithmException failure) {throw new IllegalStateException(failure);}
    }
    private record Preparation(Receipt replay,ManagedDraft draft,Physical physical) { }

    public record Receipt(String listingId, String requestId, String changeId, String delistRecordId,
                          String previousOwnerCustomerId, String ownerCustomerId, String listingStatus,
                          String resultingVersion) { }
}
