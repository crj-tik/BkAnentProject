package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import com.bkanent.listing.entity.ListingStatusRecordEntity;
import com.bkanent.listing.mapper.ListingStatusRecordMapper;
import com.bkanent.listing.model.ListingApplicationRequest;
import com.bkanent.listing.model.ListingApplicationResponse;
import com.bkanent.listing.model.ListingApplicationReviewRequest;
import com.bkanent.listing.model.ListingApplicationReviewResponse;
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
import java.util.UUID;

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
    private final JdbcTemplate jdbc;
    private final ListingApplicationReviewAuthorization reviewAuthorization;
    private final ListingApplicationReviewStore reviews;
    private final ListingStatusRecordMapper history;
    private ListingHrApplicationOrigin hrOriginal;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrOriginal(ListingHrApplicationOrigin candidate){hrOriginal=candidate;}

    public ListingApplicationService(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                     ListingDelistService delists, ListingRagOutbox outbox,
                                     ListingCommandReceiptService receipts, CustomerProfileVerifyClient customers,
                                     ListingApplicationReviewAuthorization reviewAuthorization, ListingStatusRecordMapper history) {
        this.jdbc = jdbc;
        this.reviewAuthorization = reviewAuthorization;
        this.reviews = new ListingApplicationReviewStore(jdbc);
        this.history = history;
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

    private ListingHrAppointmentParentFence hrParentFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrParentFence(ListingHrAppointmentParentFence gate){hrParentFence=gate;}

    private ListingHrScopeAdmission hrIntake;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrScopeAdmission(ListingHrScopeAdmission actual){hrIntake=actual;}

    public ListingApplicationResponse submit(long id, ListingApplicationRequest request) {
        return submit(id, request, null);
    }

    ListingApplicationResponse submitStudio(StudioListingApplicationSubmit.Verified grant) {
        var cmd = grant.command();
        return submit(cmd.listingId(), new ListingApplicationRequest(grant.businessKey(), cmd.expectedVersion(), null), grant);
    }

    private ListingApplicationResponse submit(long id, ListingApplicationRequest request,
                                              StudioListingApplicationSubmit.Verified grant) {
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
            if (grant != null) grant.requireCurrentOwner(jdbc);
            byte[] hash = grant != null ? receipts.requestHash(grant.intent())
                    : receipts.requestHash(List.of(id, request.requestId(), request.expectedVersion(),
                    request.expectedDelistRecordId() == null ? 0L : request.expectedDelistRecordId()));
            var previous = store.replay(id, actor, request.requestId(), hash);
            if (previous != null) {
                if (grant != null) grant.requireBoundReceipt(receipts,previous.applicationId());
                return new Preparation(hash, previous, null);
            }
            store.rejectPending(id);
            requirePhysicalIdentity(id);
            var row = delists.readDraftFacts(id, SUBMIT);
            String type = submissionType(id, request, row);
            if (grant != null) grant.requireFirst(row, type);
            return new Preparation(hash, null, row);
        });
        if (prepared.replay() != null) return prepared.replay();

        var owner = prepared.row().draft().ownerCustomerId();
        // 业主只取自原域刚读到的本版草稿；委托不接受客户端自报的业主或其核验结论。
        var proof = grant == null ? customers.verifyForListingSubmissionEvidence(id, prepared.row().version(),
                owner, request.requestId()) : customers.verifyStudioSubmissionOwner(grant.command(), grant.delegation(), owner, grant.expires());
        try {
            return write.execute(tx -> {
                var scope=hrIntake==null?null:hrIntake.original(actor);
                if(scope!=null)hrIntake.locks(actor);
                // InnoDB must not establish a consistent-read snapshot until BOTH writer locks have been acquired.
                outbox.lock(id);
                delists.requireOwnedListing(id, SUBMIT, true);
                if (grant != null) grant.requireCurrentOwner(jdbc);
                var previous = store.replay(id, actor, request.requestId(), prepared.hash());
                if (previous != null) {
                    if (grant != null) grant.requireBoundReceipt(receipts,previous.applicationId());
                    return previous;
                }
                store.rejectPending(id);
                requirePhysicalIdentity(id);
                var current = delists.readDraftFacts(id, SUBMIT);
                String type = submissionType(id, request, current);
                if (grant != null) grant.requireFirst(current, type);
                if (!current.equals(prepared.row())) throw ListingDelistConflict.LISTING_VERSION_CONFLICT.failure();
                Instant now = Instant.now();
                requireLive(actor, proof.expiresAt(), now);
                if(scope!=null)hrIntake.allowCreation(scope);
                var accepted = store.insert(id, actor, request, prepared.hash(), type, current, now, proof.ownerIdentityRevision(),
                        AuthzRequestScope.requireCurrent().context().companyId());
                if (grant != null) grant.bindReceipt(receipts, accepted.applicationId());
                if(hrOriginal!=null)hrOriginal.record(id,accepted,actor,prepared.hash());
                if(scope!=null)hrIntake.record(scope,ListingHrScopeAdmission.Kind.APPLICATION,accepted.applicationId());
                // The unique-key insert itself can wait. Never commit after that wait with an expired proof.
                requireLive(actor, proof.expiresAt(), Instant.now());
                if (grant != null) grant.requireLive();
                return accepted;
            });
        } catch (DuplicateKeyException duplicate) {
            // The unique constraints also cover different listings racing on one actor/key. Read AFTER rollback,
            // in a fresh authorized snapshot, never from the losing transaction's earlier read view.
            return read.execute(tx -> {
                delists.requireOwnedListing(id, SUBMIT, false);
                if (grant != null) grant.requireCurrentOwner(jdbc);
                var previous = store.replay(id, actor, request.requestId(), prepared.hash());
                if (previous != null) {
                    if (grant != null) grant.requireBoundReceipt(receipts,previous.applicationId());
                    return previous;
                }
                store.rejectPending(id);
                throw duplicate; // Not an idempotency or pending collision (e.g. a UUID collision).
            });
        }
    }

    private void requirePhysicalIdentity(long id) {
        // 旧已受理申请原回执优先，新的正式申请必须先有真实固定结构标识。
        if(!ListingDelistService.hasPhysicalIdentity(jdbc,id)) throw ListingDelistConflict.PHYSICAL_IDENTITY_REQUIRED.failure();
    }

    com.bkanent.common.listing.StudioListingApplication.Fact readStudioReceipt(
            com.bkanent.common.listing.StudioListingApplicationReceipt.Request request) {
        validateTarget(request.listingId(), request.applicationId());
        return read.execute(tx -> {
            // 与原申请 get 使用完全相同的现权判定；下面只投影本工作原受理的必要列。
            authorizeApplicationRead(request.listingId(), request.applicationId());
            long actor = AuthzRequestScope.actorId();
            Long company = AuthzRequestScope.requireCurrent().context().companyId();
            if (company == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            String key = StudioListingApplicationSubmit.businessKey(request.workId(),request.runId());
            var own = receipts.find(actor, StudioListingApplicationSubmit.RECEIPT, key);
            byte[] expected = receipts.requestHash(StudioListingApplicationSubmit.receiptBinding(request.workId(),
                    request.runId(),request.listingId(),request.applicationId(),request.submittedVersion(),actor,company));
            if (own.isEmpty() || !Long.valueOf(request.listingId()).equals(own.get().listingId())
                    || !"COMPLETED".equals(own.get().status()) || !java.util.Arrays.equals(expected,own.get().requestHash()))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var matched = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM listing_application WHERE application_id=? AND listing_id=? AND submitted_version=?
                       AND actor_user_id=? AND submitted_company_id=? AND request_id=? AND type='FIRST'
                    """,Integer.class,request.applicationId(),request.listingId(),request.submittedVersion(),actor,company,key);
            if (!Integer.valueOf(1).equals(matched)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return new com.bkanent.common.listing.StudioListingApplication.Fact(request.applicationId(),
                    request.listingId(),request.submittedVersion(),"PENDING");
        });
    }

    public ListingApplicationResponse get(long id, String applicationId) {
        validateTarget(id, applicationId);
        return read.execute(tx -> {
            authorizeApplicationRead(id, applicationId);
            return store.get(id, applicationId, false);
        });
    }

    public ListingApplicationReviewResponse getReview(long id, String applicationId) {
        validateTarget(id, applicationId);
        return read.execute(tx -> {
            authorizeApplicationRead(id, applicationId);
            return reviews.get(id, applicationId);
        });
    }

    private static void validateTarget(long id, String applicationId) {
        if (id <= 0) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "listingId");
        if (applicationId == null || !APPLICATION_ID.matcher(applicationId).matches()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "applicationId");
        }
    }

    private void authorizeApplicationRead(long id, String applicationId) {
        if (reviewAuthorization.mayAttempt(id) || reviewAuthorization.queueCompany() != null) {
            try {
                authorizeReview(id, applicationId, false);
                return;
            } catch (AuthzException denied) {
                if (denied.code() != AuthzErrorCode.PERMISSION_DENIED) throw denied;
                // 负责人读取和审核使用各自的权限。
            }
        }
        delists.requireOwnedListing(id, ListingDelistService.managementReadOperation(), false);
    }

    /** 决定、上架、流水、索引事件和不可变回执在同一数据库事务中完成。 */
    public ListingApplicationReviewResponse review(long id, String applicationId, ListingApplicationReviewRequest request) {
        reviewAuthorization.requireAttempt(id);
        validateTarget(id, applicationId);
        if (request == null || request.requestId() == null || !REQUEST_ID.matcher(request.requestId()).matches()
                || request.expectedSubmittedVersion() == null || request.expectedSubmittedVersion() < 0
                || !("APPROVE".equals(request.decision()) || "RETURN".equals(request.decision()))
                || request.reason() != null && (request.reason().isBlank() || request.reason().length() > 255)
                || "RETURN".equals(request.decision()) && request.reason() == null) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "review");
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Listing review requires a non-transactional caller");
        }
        long actor = AuthzRequestScope.actorId();
        var requestIdentity = List.of(id, applicationId, request);
        var approval = "APPROVE".equals(request.decision())
                ? prepareApprovalOrReplay(id, applicationId, request, actor, requestIdentity) : null;
        if (approval != null && approval.replay() != null) return approval.replay();
        CustomerProfileVerifyClient.ApprovalOwnerEvidence proof = null;
        if (approval != null) {
            try {
                // 外域比对不持有房源写锁；返回后还要重新核实本次审核和独占有效期。
                var selected = approval.application();
                proof = customers.verifyForListingApprovalOwner(approval.company(), id, applicationId,
                        request.expectedSubmittedVersion(), request.requestId(), Long.parseLong(selected.facts().ownerCustomerId()),
                        Long.parseLong(selected.ownerIdentityRevision()));
                if (!proof.matches()) throw new ListingApplicationConflict("OWNER_IDENTITY_CHANGED");
            } catch (RuntimeException failure) {
                var saved = read.execute(tx -> {
                    authorizeReview(id, applicationId, false);
                    return reviews.replay(id, applicationId, actor, request.requestId(), approval.hash());
                });
                if (saved != null) return saved;
                throw failure;
            }
        }
        var verifiedOwner = proof;
        try {
            return write.execute(tx -> {
                outbox.lock(id);
                authorizeReview(id, applicationId, true);
                byte[] hash = approval == null ? receipts.requestHash(requestIdentity) : approval.hash();
                var previous = reviews.replay(id, applicationId, actor, request.requestId(), hash);
                if (previous != null) return previous;
                var application = requirePendingApplication(id, applicationId, request);
                var row = delists.readDraftFacts(id, (owner, broker) -> requireReviewScope(id, applicationId, owner, broker));
                String reviewId = UUID.randomUUID().toString();
                Long statusRecordId = null;
                String eventId = null;
                String status = row.status();
                long version = row.version();
                if (approval != null) {
                    requireCurrentSubmission(id, application, row);
                    if (!application.equals(approval.application()) || !row.equals(approval.draft())
                            || !Objects.equals(requireApprovalCompany(id, applicationId), approval.company())) {
                        throw ListingDelistConflict.LISTING_VERSION_CONFLICT.failure();
                    }
                    requireLive(actor, verifiedOwner.expiresAt(), Instant.now());
                    if(hrParentFence!=null)hrParentFence.requireUnreserved(id);
                    int changed = jdbc.update("""
                            UPDATE listing_info SET status='ON_SALE',version=version+1,updated_at=CURRENT_TIMESTAMP
                            WHERE id=? AND version=? AND status=? AND deleted=0
                            """, id, version, status);
                    if (changed != 1) throw ListingDelistConflict.LISTING_VERSION_CONFLICT.failure();
                    var record = new ListingStatusRecordEntity();
                    record.setListingId(id);
                    record.setFromStatus(status);
                    record.setToStatus("ON_SALE");
                    record.setAction("LISTING_APPROVED");
                    record.setReason(request.reason());
                    record.setOperatorUserId(actor);
                    record.setRequestId(reviewId);
                    if (history.insert(record) != 1 || record.getId() == null) {
                        throw new IllegalStateException("Missing listing status record ID");
                    }
                    statusRecordId = record.getId();
                    eventId = outbox.publishCurrent(id).eventId();
                    status = "ON_SALE";
                    version++;
                }
                var result = reviews.save(id, applicationId, reviewId, actor, request, hash, status, version,
                        statusRecordId, eventId);
                requireReviewScope(id, applicationId, row.ownerUserId(), row.brokerId());
                if (verifiedOwner != null) requireLive(actor, verifiedOwner.expiresAt(), Instant.now());
                return result;
            });
        } catch (DuplicateKeyException conflict) {
            return read.execute(tx -> {
                authorizeReview(id, applicationId, false);
                var prior = reviews.replay(id, applicationId, actor, request.requestId(), receipts.requestHash(requestIdentity));
                if (prior != null) return prior;
                throw conflict;
            });
        }
    }

    private ApprovalPreparation prepareApprovalOrReplay(long id, String applicationId, ListingApplicationReviewRequest request,
                                                        long actor, List<?> requestIdentity) {
        try {
            return prepareApproval(id, applicationId, request, actor, requestIdentity);
        } catch (ListingApplicationConflict failure) {
            if (!"HISTORY_INSUFFICIENT".equals(failure.getMessage())) throw failure;
            // 首审与另一笔同请求并发时，旧申请和刚落库的上架历史可能不一致。
            // 原读事务已结束：重新鉴权，只查确切原回执，不降低历史校验或再审批。
            return read.execute(tx -> {
                authorizeReview(id, applicationId, false);
                byte[] hash = receipts.requestHash(requestIdentity);
                var prior = reviews.replay(id, applicationId, actor, request.requestId(), hash);
                if (prior == null) throw failure;
                return new ApprovalPreparation(prior, null, null, null, hash);
            });
        }
    }

    private ApprovalPreparation prepareApproval(long id, String applicationId, ListingApplicationReviewRequest request,
                                                long actor, List<?> requestIdentity) {
        return read.execute(tx -> {
            authorizeReview(id, applicationId, false);
            byte[] hash = receipts.requestHash(requestIdentity);
            var prior = reviews.replay(id, applicationId, actor, request.requestId(), hash);
            if (prior != null) return new ApprovalPreparation(prior, null, null, null, hash);
            var application = requirePendingApplication(id, applicationId, request);
            var row = delists.readDraftFacts(id, (owner, broker) -> requireReviewScope(id, applicationId, owner, broker));
            requireCurrentSubmission(id, application, row);
            if (application.ownerIdentityRevision() == null) {
                throw new ListingApplicationConflict("OWNER_IDENTITY_EVIDENCE_UNAVAILABLE");
            }
            return new ApprovalPreparation(null, application, row, requireApprovalCompany(id, applicationId), hash);
        });
    }

    private Long requireApprovalCompany(long id, String applicationId) {
        Long company = AuthzRequestScope.requireCurrent().context().companyId();
        if (company == null || !company.equals(store.submittedCompany(id, applicationId))) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        return company;
    }

    private ListingApplicationResponse requirePendingApplication(long id, String applicationId,
                                                                 ListingApplicationReviewRequest request) {
        var application = store.get(id, applicationId, false);
        if (!"PENDING".equals(application.status())) throw new ListingApplicationConflict("APPLICATION_ALREADY_REVIEWED");
        if (!request.expectedSubmittedVersion().toString().equals(application.submittedVersion())) {
            throw new ListingApplicationConflict("APPLICATION_VERSION_CONFLICT");
        }
        return application;
    }

    private record ApprovalPreparation(ListingApplicationReviewResponse replay, ListingApplicationResponse application,
                                       ManagedDraft draft, Long company, byte[] hash) { }

    private void authorizeReview(long id, String applicationId, boolean lock) {
        jdbc.query("SELECT owner_user_id,broker_id FROM listing_info WHERE id=? AND deleted=0" + (lock ? " FOR UPDATE" : ""), rs -> {
            if (!rs.next()) throw new RagException(RagErrorCode.NOT_FOUND);
            requireReviewScope(id, applicationId, rs.getObject(1, Long.class), rs.getObject(2, Long.class));
            return null;
        }, id);
    }

    private void requireReviewScope(long id, String applicationId, Long owner, Long broker) {
        Long company = reviewAuthorization.queueCompany();
        if (company != null && store.queueOwns(id, applicationId, company, AuthzRequestScope.actorId())) return;
        reviewAuthorization.require(id, owner, broker);
    }

    public com.bkanent.listing.model.ListingApplicationQueuePage reviewQueue(String after, int limit) {
        long company = reviewAuthorization.requireQueueCompany();
        long actor = AuthzRequestScope.actorId();
        if (limit < 1 || limit > 50 || after != null && !APPLICATION_ID.matcher(after).matches()) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, "queue");
        }
        return read.execute(tx -> {
            var page = store.queue(company, actor, after, limit);
            if (reviewAuthorization.requireQueueCompany() != company) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return page;
        });
    }

    private void requireCurrentSubmission(long id, ListingApplicationResponse application, ManagedDraft row) {
        var binding = reviews.binding(application.applicationId());
        if (!binding.recorded()) throw new ListingApplicationConflict("APPLICATION_BINDING_UNAVAILABLE");
        if (!Objects.equals(binding.ownerUserId(), row.ownerUserId()) || !Objects.equals(binding.brokerId(), row.brokerId())
                || !row.version().toString().equals(application.submittedVersion())) {
            throw ListingDelistConflict.LISTING_VERSION_CONFLICT.failure();
        }
        var facts = application.facts();
        var current = row.draft();
        if (!Objects.equals(facts.ownerCustomerId(), String.valueOf(current.ownerCustomerId()))
                || !Objects.equals(facts.title(), current.title()) || !Objects.equals(facts.address(), current.address())
                || !Objects.equals(facts.layout(), current.layout()) || current.area() == null || current.askingPriceYuan() == null
                || new java.math.BigDecimal(facts.areaSquareMetres()).compareTo(current.area()) != 0
                || new java.math.BigDecimal(facts.askingPriceYuan()).compareTo(current.askingPriceYuan()) != 0) {
            throw new ListingApplicationConflict("SUBMITTED_FACTS_CHANGED");
        }
        String type = submissionType(id, new ListingApplicationRequest("review", row.version(),
                application.delistRecordId() == null ? null : Long.valueOf(application.delistRecordId())), row);
        boolean incomparable = "RELIST".equals(type) && !row.relistCycleAvailable();
        Long comparableVersion = row.relistCycleAvailable() ? row.snapshot().listingVersion() : null;
        // 审批只接受这次送审的比较状态、房源及版本；历史批准或之后找到的基线不能替代本次证据。
        if (!application.type().equals(type) || Boolean.TRUE.equals(application.historyIncomparable()) != incomparable
                || !Objects.equals(application.snapshotVersion(), comparableVersion == null ? null : comparableVersion.toString())) {
            throw new ListingApplicationConflict("DELIST_CYCLE_CONFLICT");
        }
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
        if (!Objects.equals(request.expectedDelistRecordId(), row.currentDelistRecordId())) {
            throw new ListingApplicationConflict("DELIST_CYCLE_CONFLICT");
        }
        String type = switch (check.result()) {
            case "FIRST_APPLICATION_REQUIRED" -> "FIRST";
            case "UNCHANGED", "BASIC_FACTS_CHANGED", "OWNER_REBIND_VERIFIED" -> "RELIST";
            case "HISTORY_INSUFFICIENT" -> {
                // 仅真实处于已下架的草稿可用现行资料直送；无历史不是批准，也不能跳过 Customer。
                if (!"OFFLINE".equals(row.status())) throw new ListingApplicationConflict(check.result(), check.issues());
                yield "RELIST";
            }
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
