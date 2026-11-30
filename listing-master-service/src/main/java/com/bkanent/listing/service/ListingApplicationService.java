package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import com.bkanent.listing.model.ListingApplicationRequest;
import com.bkanent.listing.model.ListingApplicationResponse;
import com.bkanent.listing.rag.ListingRagOutbox;
import com.bkanent.listing.service.ListingDelistService.ManagedDraft;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Accepts an owner's submission for review. Only the application/atomic receipt is created. */
@Service
public class ListingApplicationService {
    private static final String SUBMIT = "listing.status.update.own";
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Pattern APPLICATION_ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private final TransactionTemplate read;
    private final TransactionTemplate write;
    private final ListingApplicationStore store;
    private final ListingDelistService delists;
    private final ListingRagOutbox outbox;
    private final ListingCommandReceiptService receipts;
    private final CustomerProfileVerifyClient customers;

    public ListingApplicationService(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                     ListingDelistService delists, ListingRagOutbox outbox,
                                     ListingCommandReceiptService receipts, CustomerProfileVerifyClient customers) {
        this.store = new ListingApplicationStore(jdbc);
        this.delists = delists;
        this.outbox = outbox;
        this.receipts = receipts;
        this.customers = customers;
        this.read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.write = new TransactionTemplate(transactions);
    }

    public ListingApplicationResponse submit(long id, ListingApplicationRequest request) {
        AuthzRequestScope.requireOperation(SUBMIT);
        validate(id, request);
        // A caller's outer transaction could still hold locks during the RPC, even if suspended. Refuse it.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Listing submission requires a non-transactional caller");
        }
        long actor = AuthzRequestScope.actorId();
        var prepared = read.execute(tx -> {
            delists.requireOwnedListing(id, SUBMIT, false);
            // Fixed order and an impossible ID (0) for an absent cycle; independent of JSON property/nullable settings.
            byte[] hash = receipts.requestHash(List.of(id, request.requestId(), request.expectedVersion(),
                    request.expectedDelistRecordId() == null ? 0L : request.expectedDelistRecordId()));
            var previous = store.replay(id, actor, request.requestId(), hash);
            if (previous != null) return new Preparation(hash, previous, null);
            store.rejectPending(id);
            var row = delists.readDraftFacts(id, SUBMIT);
            submissionType(id, request, row);
            return new Preparation(hash, null, row);
        });
        if (prepared.replay() != null) return prepared.replay();

        long proofExpiry = customers.verifyForListingSubmission(id, prepared.row().version(),
                prepared.row().draft().ownerCustomerId(), request.requestId());
        try {
            return write.execute(tx -> {
                // InnoDB must not establish a consistent-read snapshot until BOTH writer locks have been acquired.
                outbox.lock(id);
                delists.requireOwnedListing(id, SUBMIT, true);
                var previous = store.replay(id, actor, request.requestId(), prepared.hash());
                if (previous != null) return previous;
                store.rejectPending(id);
                var current = delists.readDraftFacts(id, SUBMIT);
                String type = submissionType(id, request, current);
                if (!current.equals(prepared.row())) throw ListingDelistConflict.LISTING_VERSION_CONFLICT.failure();
                Instant now = Instant.now();
                requireLive(actor, proofExpiry, now);
                var accepted = store.insert(id, actor, request, prepared.hash(), type, current, now);
                // The unique-key insert itself can wait. Never commit after that wait with an expired proof.
                requireLive(actor, proofExpiry, Instant.now());
                return accepted;
            });
        } catch (DuplicateKeyException duplicate) {
            // The unique constraints also cover different listings racing on one actor/key. Read AFTER rollback,
            // in a fresh authorized snapshot, never from the losing transaction's earlier read view.
            return read.execute(tx -> {
                delists.requireOwnedListing(id, SUBMIT, false);
                var previous = store.replay(id, actor, request.requestId(), prepared.hash());
                if (previous != null) return previous;
                store.rejectPending(id);
                throw duplicate; // Not an idempotency or pending collision (e.g. a UUID collision).
            });
        }
    }

    public ListingApplicationResponse get(long id, String applicationId) {
        String operation = ListingDelistService.managementReadOperation();
        AuthzRequestScope.requireOperation(operation);
        if (id <= 0) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "listingId");
        if (applicationId == null || !APPLICATION_ID.matcher(applicationId).matches()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "applicationId");
        }
        return read.execute(tx -> {
            delists.requireOwnedListing(id, operation, false);
            return store.get(id, applicationId, false);
        });
    }

    private static void validate(long id, ListingApplicationRequest request) {
        if (id <= 0) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "listingId");
        if (request == null || request.requestId() == null || !REQUEST_ID.matcher(request.requestId()).matches()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "requestId");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 0) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "expectedVersion");
        }
        if (request.expectedDelistRecordId() != null && request.expectedDelistRecordId() <= 0) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "expectedDelistRecordId");
        }
    }

    private static String submissionType(long id, ListingApplicationRequest request, ManagedDraft row) {
        if (!request.expectedVersion().equals(row.version())) throw ListingDelistConflict.LISTING_VERSION_CONFLICT.failure();
        var check = row.precheck(id);
        if (!Objects.equals(request.expectedDelistRecordId(), row.snapshot().delistRecordId())) {
            throw new ListingApplicationConflict("DELIST_CYCLE_CONFLICT");
        }
        String type = switch (check.result()) {
            case "FIRST_APPLICATION_REQUIRED" -> "FIRST";
            case "UNCHANGED", "BASIC_FACTS_CHANGED" -> "RELIST";
            default -> throw new ListingApplicationConflict(check.result(), check.issues());
        };
        // FIRST_APPLICATION_REQUIRED classifies history, not eligibility: the same six fields must all be valid.
        if (!check.issues().isEmpty()) throw new ListingApplicationConflict("CURRENT_FACTS_INVALID", check.issues());
        return type;
    }

    private static void requireLive(long actor, long proofExpiry, Instant now) {
        if (AuthzRequestScope.actorId() != actor) throw new RagException(RagErrorCode.FORBIDDEN);
        if (proofExpiry <= now.getEpochSecond()) throw new ListingApplicationConflict("OWNER_VERIFICATION_EXPIRED");
    }

    private record Preparation(byte[] hash, ListingApplicationResponse replay, ManagedDraft row) { }
}
