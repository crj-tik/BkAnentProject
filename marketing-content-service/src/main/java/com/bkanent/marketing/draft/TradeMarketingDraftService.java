package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.marketing.service.MarketingCandidateReadClient;
import com.bkanent.common.rag.RagException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class TradeMarketingDraftService {
    private static final String WRITE = "marketing.draft.write.own";
    private static final String SHOWCASE = "SHOWCASE";
    private static final String CASE = "COMPLETED_CASE";
    private static final String PREFIX = "mtd-";
    private static final String UUID_PATTERN = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final String ID_PATTERN = PREFIX + UUID_PATTERN;
    private static final String REVISION_SELECT = """
            SELECT r.draft_id,r.revision,r.source_system,r.source_id,r.marketing_use,r.listing_version,r.basis_ref,
                   r.title,r.body,r.content_digest,r.saved_ms,r.request_hash, l.legacy_content_id,l.legacy_revision,l.legacy_hash,
                   fix.source_packet_id,fix.source_finding_id,fix.source_revision
            FROM marketing_trade_draft_revision r
            JOIN marketing_trade_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
            LEFT JOIN marketing_trade_draft_sale_origin l ON l.draft_id=d.draft_id AND l.actor_user_id=d.actor_user_id
            LEFT JOIN marketing_trade_draft_correction fix
              ON fix.draft_id=r.draft_id AND fix.revision=r.revision AND fix.actor_user_id=r.actor_user_id
            """;

    private static final String REVIEW_SELECT = """
            SELECT review_id,draft_id,revision,content_digest,source_system,source_id,marketing_use,listing_version,
                   basis_ref,listing_status,source_observed_ms,submitted_ms,request_hash
            FROM marketing_trade_draft_review
            WHERE actor_user_id=?
            """;

    private static final String DECISION_SELECT = """
            SELECT d.decision_id,d.review_id,r.draft_id,r.revision,r.content_digest,r.marketing_use,r.listing_version,
                   r.basis_ref,d.outcome,d.observed_ms,d.decided_ms,d.request_hash,n.reason
            FROM marketing_trade_draft_decision d JOIN marketing_trade_draft_review r
            ON d.review_id=r.review_id AND d.actor_user_id=r.actor_user_id
            LEFT JOIN marketing_trade_draft_return_reason n ON n.decision_id=d.decision_id AND d.outcome='REQUEST_CHANGES'
            WHERE d.actor_user_id=?
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final MarketingCandidateReadClient candidates;
    private final ObjectMapper mapper;
    private MarketingHrTradeContinuation handoffTrade;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrTradeContinuation(MarketingHrTradeContinuation actual) { this.handoffTrade=actual; }
    private MarketingHrTradeDraftOrigin hrDraftOrigin;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrDraftOrigin(MarketingHrTradeDraftOrigin origin) { this.hrDraftOrigin=origin; }

    public TradeMarketingDraftService(JdbcTemplate jdbc, PlatformTransactionManager tx,
                                      MarketingCandidateReadClient candidates, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.candidates = candidates;
        this.mapper = mapper;
    }

    public DraftView save(SaveRequest input) {
        return save(input, null, null);
    }

    public DraftView fromSale(ConvertRequest input) {
        if (input == null || !validSaleOrigin(input.origin())) throw invalid();
        return save(new SaveRequest(input.requestId(), null, 0L, input.candidate()), input.origin(), null);
    }

    public DraftView reviseFromFinding(String id, String packetId, CorrectionRequest input) {
        long actor = actor();
        if (id == null || !id.matches(ID_PATTERN) || packetId == null || !packetId.matches("mtp-" + UUID_PATTERN)
                || input == null || !validRequestId(input.requestId())
                || input.findingId() == null || !input.findingId().matches("mtf-" + UUID_PATTERN)) throw invalid();
        var source = correctionSource(id, packetId, input.findingId(), actor);
        var original = read(id, source.origin().revision());
        var originalEvidence = reviewCandidate(original,
                new SubmitRequest(input.requestId(), source.origin().revision(), source.digest()));
        var exact = input.candidate() == null ? originalEvidence : input.candidate();
        // 原退回只证明来路；新稿必须同房，成交案例也不能降回签约样板。
        if (!originalEvidence.listingRef().equals(exact.listingRef())
                || CASE.equals(originalEvidence.marketingUse()) && !CASE.equals(exact.marketingUse())) throw conflict();
        return save(new SaveRequest(input.requestId(), id, source.origin().revision(), exact), null,
                new CorrectionContext(source, originalEvidence));
    }

    private CorrectionSource correctionSource(String id, String packet, String finding, long actor) {
        var rows = jdbc.query("""
                SELECT p.revision,c.content_digest
                FROM marketing_trade_image_finding f
                JOIN marketing_trade_image_review_packet p ON p.packet_id=f.packet_id AND p.actor_user_id=f.actor_user_id
                JOIN marketing_trade_image_candidate c ON c.candidate_id=p.candidate_id AND c.draft_id=p.draft_id
                  AND c.actor_user_id=p.actor_user_id AND c.revision=p.revision
                WHERE p.draft_id=? AND p.packet_id=? AND f.finding_id=? AND p.actor_user_id=?
                """, (r, n) -> new CorrectionSource(new CorrectionOrigin(packet, finding, r.getLong(1)),
                HexFormat.of().formatHex(r.getBytes(2))), id, packet, finding, actor);
        if (rows.size() != 1) throw denied();
        return rows.get(0);
    }

    static boolean validSaleOrigin(SaleOrigin origin) {
        return origin != null && origin.contentId() != null
                && origin.contentId().matches("mwd-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                && origin.revision() != null && origin.revision() > 0
                && origin.contentHash() != null && origin.contentHash().matches("[a-f0-9]{64}");
    }

    DraftView fromSaleShowcaseWorkflow(SaleOrigin origin, String originalRunId, String requestId,
                                           com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        if (!validSaleOrigin(origin) || originalRunId == null || requestId == null
                || !originalRunId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw invalid();
        Runnable authorize = () -> {
            if (!WRITE.equals(lease.requireDelegatedOperation())
                    || lease.authorizationContext().allowedOperations().contains("listing.read.all")) throw denied();
            lease.requireOperation("listing.read");
        };
        authorize.run();
        long actor = Long.parseLong(lease.authorizationContext().actorId());
        // 业务键只绑定本次明确动作和原修订；挂牌后来换版或办结，同键回读仍返回原私稿。
        String key = "showcase:" + digest(requestId);
        byte[] hash = bytes(digest(String.join("\n", "supervised-showcase:v1", originalRunId,
                origin.contentId(), origin.revision().toString(), origin.contentHash())));
        var previous = byRequest(actor, key);
        if (previous != null) return replay(previous, hash, authorize);
        try {
            var listing = workflowSaleListing(origin, actor);
            var candidate = candidates.findWorkflowShowcase(listing, lease);
            if (candidate != null) {
                return save(new SaveRequest(key, null, 0L, candidate), origin, null, actor, authorize,
                        exact -> candidates.checkWorkflowShowcase(exact, lease), hash, lease.authorizationContext());
            }
            authorize.run();
            var committed = byRequest(actor, key);
            if (committed != null) return replay(committed, hash, authorize);
            verifySaleOrigin(origin, listing, actor, false);
            return null;
        } catch (RagException | AuthzException failure) {
            var committed = byRequest(actor, key);
            if (committed != null) return replay(committed, hash, authorize);
            throw failure;
        }
    }

    private ListingRef workflowSaleListing(SaleOrigin origin, long actor) {
        long head = readSaleHead(origin, actor, false);
        if (head != origin.revision()) throw conflict();
        var refs = jdbc.query("""
                SELECT draft_json FROM marketing_workflow_draft_revision
                WHERE content_id=? AND revision_no=? AND content_hash=?
                """, (r, n) -> {
            try {
                var ref = mapper.readTree(r.getString(1)).at("/listingSnapshot/listingRef");
                return new ListingRef(ref.path("sourceSystem").asText(), ref.path("sourceId").asText());
            } catch (JsonProcessingException | IllegalArgumentException malformed) {
                throw conflict();
            }
        }, origin.contentId(), origin.revision(), origin.contentHash());
        if (refs.size() != 1) throw conflict();
        var ref = refs.get(0);
        verifySaleRevision(origin, ref, head, false);
        return ref;
    }

    private DraftView save(SaveRequest input, SaleOrigin origin, CorrectionContext remediation) {
        long actor = actor();
        return save(input, origin, remediation, actor, () -> ensureActor(actor), this::checkCandidate, null,
                AuthzRequestScope.requireCurrent().context());
    }

    private DraftView save(SaveRequest input, SaleOrigin origin, CorrectionContext remediation, long actor,
                           Runnable authorize, java.util.function.Function<ListingMarketingCandidateCheckInput,
                           ListingMarketingCandidatePage.Item> verifySource, byte[] commandHash, AuthorizationContext authority) {
        authorize.run();
        var correction = remediation == null ? null : remediation.source();
        if (input == null || input.candidate() == null || !validRequestId(input.requestId()) || input.expectedRevision() == null
                || input.expectedRevision() == Long.MAX_VALUE
                || (input.draftId() == null ? input.expectedRevision() != 0
                : !input.draftId().matches(ID_PATTERN) || input.expectedRevision() < 1)) throw invalid();
        var exact = input.candidate();
        if (input.handoff()!=null && (handoffTrade==null || origin!=null || remediation!=null || commandHash!=null)) throw invalid();
        var continuing=input.handoff()==null?null:handoffTrade.precheck(input,actor);
        if (!SHOWCASE.equals(exact.marketingUse()) && !CASE.equals(exact.marketingUse())) throw invalid();
        if (!"legacy-local".equals(exact.listingRef().sourceSystem()) || !exact.listingRef().sourceId().matches("[1-9][0-9]{0,18}")) {
            throw invalid();
        }
        String requestMaterial = String.join("\n", "trade-marketing-save:v2", input.draftId() == null ? "" : input.draftId(),
                input.expectedRevision().toString(), exact.listingRef().sourceSystem(), exact.listingRef().sourceId(),
                exact.marketingUse(), exact.expectedListingVersion(), exact.expectedBasisRef());
        if (origin != null) {
            requestMaterial = String.join("\n", requestMaterial, "from-sale", origin.contentId(),
                    origin.revision().toString(), origin.contentHash());
        }
        if (correction != null) {
            requestMaterial = String.join("\n", requestMaterial, "after-image-finding", correction.origin().packetId(),
                    correction.origin().findingId(), correction.digest());
        }
        if (continuing!=null) requestMaterial=String.join("\n",requestMaterial,"handoff-private-new-work-v1",continuing.ref().toString(),
                Long.toString(continuing.version()),continuing.manifest(),continuing.original(),Long.toString(continuing.originalRevision()),continuing.digest());
        byte[] hash = commandHash == null ? bytes(digest(requestMaterial)) : commandHash;
        var observed = input.draftId() == null ? null : readHead(input.draftId(), actor, false);
        var previous = byRequest(actor, input.requestId());
        if (previous != null) return replay(previous, hash, authorize);
        if (observed != null) {
            ensureEditable(observed, input);
            if (observed.revision() != input.expectedRevision()) throw conflict();
        }

        if (origin != null) verifySaleOrigin(origin, exact.listingRef(), actor, false);

        try {
            // Network evidence must be obtained before taking a draft database lock. Only a private draft results.
            var checked = continuing==null?verifySource.apply(exact):handoffTrade.readCompletedSource(continuing,actor,exact,verifySource);
            return Objects.requireNonNull(transaction.execute(tx -> {
                authorize.run();
                var head = input.draftId() == null ? null : readHead(input.draftId(), actor, true);
                Long saleHead = origin == null ? null : readSaleHead(origin, actor, true);
                var repeated = byRequest(actor, input.requestId());
                if (repeated != null) return replay(repeated, hash, authorize);
                if (continuing!=null) handoffTrade.recheckInWrite(input,actor,continuing);
                else if (head!=null && handoffTrade!=null) handoffTrade.requireOriginalEditable(input.draftId());
                if (origin != null) verifySaleRevision(origin, exact.listingRef(), saleHead, true);
                if (head != null) {
                    ensureEditable(head, input);
                    if (head.revision() != input.expectedRevision()) throw conflict();
                }
                if (correction != null) {
                    var current = correctionSource(input.draftId(), correction.origin().packetId(),
                            correction.origin().findingId(), actor);
                    // 锁内核的是原退回与草稿头；新用途、新挂牌版本已由 Listing 单独核实。
                    if (!correction.equals(current) || !remediation.originalEvidence().equals(
                            reviewCandidate(read(input.draftId(), null), new SubmitRequest(input.requestId(),
                                    correction.origin().revision(), correction.digest())))) throw conflict();
                }
                String id = head == null ? PREFIX + UUID.randomUUID() : input.draftId();
                long revision = input.expectedRevision() + 1;
                long now = System.currentTimeMillis();
                var template = template(exact.marketingUse());
                String content = contentDigest(exact, template);
                if (head == null) {
                    jdbc.update("""
                            INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                            VALUES (?,?,?,?,?,1)
                            """, id, actor, checked.listingRef().sourceSystem(), checked.listingRef().sourceId(), checked.marketingUse());
                } else {
                    int updated = jdbc.update("""
                        UPDATE marketing_trade_draft SET current_revision=?,marketing_use=?
                        WHERE draft_id=? AND actor_user_id=? AND current_revision=?
                        """, revision, checked.marketingUse(), id, actor, head.revision());
                    if (updated != 1) throw conflict();
                }
                jdbc.update("""
                        INSERT INTO marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,
                            source_system,source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, id, revision, actor, input.requestId(), hash, checked.listingRef().sourceSystem(),
                        checked.listingRef().sourceId(), checked.marketingUse(), checked.listingVersion(), checked.basisRef(),
                        template.title(), template.body(), bytes(content), now);
                recordOriginalScope(id, revision, actor, bytes(content), authority);
                if (continuing!=null) handoffTrade.record(continuing,id,actor,hash);
                if (hrDraftOrigin!=null && origin==null && correction==null) hrDraftOrigin.record(id,revision,actor,bytes(content));
                if (origin != null) {
                    jdbc.update("""
                            INSERT INTO marketing_trade_draft_sale_origin
                                (draft_id,actor_user_id,legacy_content_id,legacy_revision,legacy_hash)
                            VALUES (?,?,?,?,?)
                            """, id, actor, origin.contentId(), origin.revision(), origin.contentHash());
                }
                if (correction != null) {
                    jdbc.update("""
                            INSERT INTO marketing_trade_draft_correction
                              (draft_id,revision,actor_user_id,source_packet_id,source_finding_id,source_revision)
                            VALUES (?,?,?,?,?,?)
                            """, id, revision, actor, correction.origin().packetId(), correction.origin().findingId(),
                            correction.origin().revision());
                }
                authorize.run();
                return readOwn(id, revision, actor, authorize);
            }));
        } catch (DuplicateKeyException | RagException | AuthzException failure) {
            // A first-save loser or interrupted authority check may now have a matching original receipt.
            var committed = byRequest(actor, input.requestId());
            if (committed != null) return replay(committed, hash, authorize);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    private void recordOriginalScope(String draft, long revision, long actor, byte[] digest, AuthorizationContext auth) {
        var company = auth.companyId();
        var department = auth.departmentId();
        if (company == null || department == null || company < 1 || department < 1) return;
        // 只有已证同组织的上一修订才能延续来路；调店或旧稿改写不能给历史补造归属。
        if (revision > 1 && !Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_trade_draft_original_scope o
                JOIN marketing_trade_draft_revision v ON v.draft_id=o.draft_id AND v.revision=o.revision
                    AND v.actor_user_id=o.actor_user_id AND v.content_digest=o.content_digest
                WHERE o.draft_id=? AND o.revision=? AND o.actor_user_id=? AND o.company_id=? AND o.department_id=?
                """, Integer.class, draft, revision - 1, actor, company, department))) return;
        jdbc.update("""
                INSERT INTO marketing_trade_draft_original_scope
                    (draft_id,revision,actor_user_id,company_id,department_id,content_digest)
                VALUES (?,?,?,?,?,?)
                """, draft, revision, actor, company, department, digest);
    }

    public DraftView read(String id, Long revision) {
        long actor = actor();
        return readOwn(id, revision, actor, () -> ensureActor(actor));
    }

    ListingMarketingCandidateCheckInput readWorkflowSource(String id, long revision, String digest,
                                                            long actor, Runnable reauthorize) {
        reauthorize.run();
        var draft = readOwn(id, null, actor, reauthorize);
        // 只从数据库当前修订取来源；别的草稿、旧版本和客户端提供的房源都不能替代。
        return reviewCandidate(draft, new SubmitRequest("internal-read-only", revision, digest));
    }

    String readWorkflowPendingReview(String id, long revision, String digest, long actor, Runnable reauthorize) {
        reauthorize.run();
        var requested = new SubmitRequest("internal-pending-review-read", revision, digest);
        var head = reviewCandidate(readOwn(id, null, actor, reauthorize), requested);
        // 原待审必须仍指向同一草稿头，且没有任何决定；历史回执和退回理由都不进入此投影。
        String receipt = jdbc.query("""
                SELECT r.review_id FROM marketing_trade_draft_review r
                JOIN marketing_trade_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
                                            AND d.current_revision=r.revision
                WHERE r.actor_user_id=? AND r.draft_id=? AND r.revision=? AND r.content_digest=?
                  AND NOT EXISTS (SELECT 1 FROM marketing_trade_draft_decision x WHERE x.review_id=r.review_id)
                """, (row, n) -> row.getString(1), actor, id, revision, bytes(digest)).stream().findFirst().orElse(null);
        if (!head.equals(reviewCandidate(readOwn(id, null, actor, reauthorize), requested))) throw conflict();
        return receipt;
    }

    DraftView readOwn(String id, Long revision, long actor, Runnable reauthorize) {
        if (id == null || !id.matches(ID_PATTERN) || revision != null && revision <= 0) throw invalid();
        var rows = revision == null ? jdbc.query(REVISION_SELECT + """
                WHERE d.actor_user_id=? AND d.draft_id=? AND r.revision=d.current_revision
                """, TradeMarketingDraftService::row, actor, id) : jdbc.query(REVISION_SELECT + """
                WHERE d.actor_user_id=? AND d.draft_id=? AND r.revision=?
                """, TradeMarketingDraftService::row, actor, id, revision);
        reauthorize.run();
        if (rows.size() != 1) throw denied();
        return rows.get(0).view();
    }

    public Continuation continuation(String id, long revision, String digest) {
        if (revision < 1 || digest == null || !digest.matches("[a-f0-9]{64}")) throw invalid();
        var requested = new SubmitRequest("internal-continuation-read", revision, digest);
        var old = reviewCandidate(read(id, null), requested);
        var fresh = candidates.findOwnTradeListing(old.listingRef(), old.marketingUse());
        if (fresh == null && SHOWCASE.equals(old.marketingUse())) {
            // 只有真实的同房办结事实才能指引转案例；依赖异常不会降级为候选。
            fresh = candidates.findOwnTradeListing(old.listingRef(), CASE);
        }
        // 核查过程中若本人草稿换版，不向旧页面返回可续作的依据。
        if (!old.equals(reviewCandidate(read(id, null), requested))) throw conflict();
        AuthzRequestScope.requireOperation("listing.read");
        if (fresh == null) return new Continuation(id, revision, "SOURCE_UNAVAILABLE", null);
        if (fresh.equals(old)) return new Continuation(id, revision, "CURRENT", null);
        String action = old.marketingUse().equals(fresh.marketingUse()) ? "REFRESH_LISTING_SOURCE" : "CONVERT_TO_COMPLETED_CASE";
        return new Continuation(id, revision, action, fresh);
    }

    public ReviewReceipt submitReview(String id, SubmitRequest input) {
        long actor = actor();
        return submitReview(id, input, actor, () -> ensureActor(actor), this::checkCandidate, null, null);
    }

    ReviewReceipt submitWorkflowConversion(String id, long revision, String digest, String requestId, String originalRun,
                                           SaleOrigin origin, com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        if (!validSaleOrigin(origin) || requestId == null || originalRun == null
                || !requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !originalRun.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw invalid();
        long actor = Long.parseLong(lease.authorizationContext().actorId());
        Runnable authorize = () -> authorizeWorkflowWrite(lease);
        String key = "supervised-review:" + digest(requestId);
        byte[] hash = bytes(digest(String.join("\n", "supervised-trade-review:v1", originalRun,
                origin.contentId(), origin.revision().toString(), origin.contentHash(), id, Long.toString(revision), digest)));
        return submitReview(id, new SubmitRequest(key, revision, digest), actor, authorize,
                exact -> checkWorkflowTradeReview(exact, lease), origin, hash);
    }

    static void authorizeWorkflowWrite(com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        if (!WRITE.equals(lease.requireDelegatedOperation())
                || lease.authorizationContext().allowedOperations().contains("listing.read.all")) throw denied();
        lease.requireOperation("listing.read");
    }

    ListingMarketingCandidatePage.Item checkWorkflowTradeReview(ListingMarketingCandidateCheckInput exact,
                                                                com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        return requireCheckedCandidate(exact, candidates.checkWorkflowTradeReview(exact, lease));
    }

    private ReviewReceipt submitReview(String id, SubmitRequest input, long actor, Runnable authorize,
            java.util.function.Function<ListingMarketingCandidateCheckInput, ListingMarketingCandidatePage.Item> check,
            SaleOrigin origin, byte[] scopedHash) {
        authorize.run();
        if (id == null || !id.matches(ID_PATTERN) || input == null || !validRequestId(input.requestId())
                || input.revision() == null || input.revision() < 1
                || input.contentDigest() == null || !input.contentDigest().matches("[a-f0-9]{64}")) throw invalid();

        if (origin != null) requireConversionOrigin(id, actor, origin);
        byte[] hash = scopedHash != null ? scopedHash : bytes(digest(String.join("\n", "trade-marketing-review:v2", id, input.revision().toString(),
                input.contentDigest())));
        var previous = reviewByRequest(actor, input.requestId());
        if (previous != null) return reviewReplay(previous, hash, authorize);

        ListingMarketingCandidateCheckInput exact;
        ListingMarketingCandidatePage.Item checked;
        long observedMs;
        try {
            exact = reviewCandidate(readOwn(id, null, actor, authorize), input);
            if (reviewByRevision(actor, id, input.revision()) != null) throw conflict();
            checked = check.apply(exact);
            observedMs = observationMillis(checked);
        } catch (AuthzException | RagException unavailable) {
            // An identical concurrent submit may have committed while we validated or rechecked facts.
            var committed = reviewByRequest(actor, input.requestId());
            if (committed != null) return reviewReplay(committed, hash, authorize);
            throw unavailable;
        }

        try {
            return Objects.requireNonNull(transaction.execute(tx -> {
                authorize.run();
                var head = readHead(id, actor, true);
                var repeated = reviewByRequest(actor, input.requestId());
                if (repeated != null) return reviewReplay(repeated, hash, authorize);
                if (handoffTrade!=null) handoffTrade.requireOriginalEditable(id);
                // 并发换稿和图文送审共用稿头锁，旧版本和已冻结的图文不再另写纯文案审核。
                if (origin != null) requireConversionOrigin(id, actor, origin);
                if (jdbc.queryForObject("""
                        SELECT COUNT(*) FROM marketing_trade_image_review_packet WHERE draft_id=? AND actor_user_id=? AND revision=?
                        """, Long.class, id, actor, input.revision()) != 0
                        || TradeMarketingImageGroupSubmissionLedger.exists(jdbc, id, actor, input.revision())) throw conflict();
                if (head.revision() != input.revision() || !head.ref().equals(exact.listingRef())
                        || !head.use().equals(exact.marketingUse())
                        || !exact.equals(reviewCandidate(readOwn(id, null, actor, authorize), input))) throw conflict();
                String reviewId = "mtr-" + UUID.randomUUID();
                long now = System.currentTimeMillis();
                jdbc.update("""
                        INSERT INTO marketing_trade_draft_review(review_id,draft_id,revision,actor_user_id,request_id,request_hash,
                            content_digest,source_system,source_id,marketing_use,listing_version,basis_ref,listing_status,
                            source_observed_ms,submitted_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, reviewId, id, input.revision(), actor, input.requestId(), hash, bytes(input.contentDigest()),
                        checked.listingRef().sourceSystem(), checked.listingRef().sourceId(), checked.marketingUse(),
                        checked.listingVersion(), checked.basisRef(), checked.listingStatus(), observedMs, now);
                authorize.run();
                return new ReviewReceipt(reviewId, id, input.revision(), input.contentDigest(), checked.listingRef(),
                        checked.marketingUse(), checked.listingVersion(), checked.basisRef(), checked.listingStatus(),
                        Instant.ofEpochMilli(observedMs), Instant.ofEpochMilli(now), "PENDING_REVIEW", false);
            }));
        } catch (DuplicateKeyException race) {
            var committed = reviewByRequest(actor, input.requestId());
            if (committed != null) return reviewReplay(committed, hash, authorize);
            throw conflict();
        }
    }

    void requireConversionOrigin(String id, long actor, SaleOrigin origin) {
        var exact = jdbc.query("""
                SELECT legacy_content_id,legacy_revision,legacy_hash FROM marketing_trade_draft_sale_origin
                WHERE draft_id=? AND actor_user_id=?
                """, (row, n) -> new SaleOrigin(row.getString(1), row.getLong(2), row.getString(3)), id, actor);
        // 绑定原工作已落账的确切来源，不能把同一经纪人别的稿件带进本任务。
        if (!exact.equals(java.util.List.of(origin))) throw denied();
    }

    public ReviewReceipt readReview(String id, long revision) {
        long actor = actor();
        if (id == null || !id.matches(ID_PATTERN) || revision < 1) throw invalid();
        var review = reviewByRevision(actor, id, revision);
        ensureActor(actor);
        if (review == null) throw denied();
        return review.receipt();
    }

    static final String PENDING_TEXT = """
            FROM marketing_trade_draft_review r
            JOIN marketing_trade_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
                                        AND d.current_revision=r.revision
            JOIN marketing_trade_draft_revision v ON v.draft_id=r.draft_id AND v.revision=r.revision
                                                 AND v.actor_user_id=r.actor_user_id AND v.content_digest=r.content_digest
            WHERE r.actor_user_id=? AND NOT EXISTS (
                SELECT 1 FROM marketing_trade_draft_decision x WHERE x.review_id=r.review_id
            )
            """;

    public PendingReviewPage pendingReviews(int page, int pageSize) {
        long actor = reviewer();
        if (page < 1 || page > 500 || pageSize < 1 || pageSize > 50) throw invalid();
        List<PendingReview> rows;
        try {
            // 先排除其他经纪人、旧修订与已办结审核，再分页。
            rows = jdbc.query("""
                    SELECT r.review_id,r.draft_id,r.revision,r.content_digest,r.marketing_use,r.submitted_ms,v.title
                    """ + PENDING_TEXT + """
                    ORDER BY r.submitted_ms DESC, r.review_id DESC
                    LIMIT ? OFFSET ?
                    """, (row, n) -> pendingRow(row), actor, pageSize + 1, (long) (page - 1) * pageSize);
        } catch (DataAccessException unavailable) {
            // A failed read is not evidence that the broker has no work.
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        ensureReviewer(actor);
        return new PendingReviewPage(rows.stream().limit(pageSize).toList(), page, pageSize,
                page < 500 && rows.size() > pageSize);
    }

    private static PendingReview pendingRow(java.sql.ResultSet row) throws java.sql.SQLException {
        String draftId = row.getString(2);
        long revision = row.getLong(3);
        String base = "/marketing/drafts/v2/trade/" + draftId;
        String revisionPath = base + "/revisions/" + revision;
        return new PendingReview("TRADE_DRAFT_TEXT_REVIEW", row.getString(1), draftId, revision,
                HexFormat.of().formatHex(row.getBytes(4)), row.getString(5), row.getString(7),
                Instant.ofEpochMilli(row.getLong(6)), "PENDING_REVIEW", revisionPath, revisionPath + "/review",
                base + "/reviews/decision", revisionPath + "/review/decision", false);
    }

    public DecisionReceipt decideReview(String id, DecisionRequest input) {
        long actor = reviewer();
        return decideReview(id, input, actor, () -> ensureReviewer(actor), this::checkCandidate, null, null);
    }

    DecisionReceipt decideWorkflowConversion(String id, DecisionRequest input, String originalRun, SaleOrigin origin,
                                            com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        if (!validSaleOrigin(origin) || input.requestId() == null || originalRun == null
                || !input.requestId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !originalRun.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw invalid();
        long actor = Long.parseLong(lease.authorizationContext().actorId());
        String key = "supervised-decision:" + digest(input.requestId());
        return decideReview(id, new DecisionRequest(key, input.reviewId(), input.revision(), input.contentDigest(),
                        input.decision(), input.reason()), actor, () -> authorizeWorkflowDecision(lease),
                exact -> checkWorkflowTradeDecision(exact, lease), origin, originalRun);
    }

    ListingMarketingCandidatePage.Item checkWorkflowTradeDecision(ListingMarketingCandidateCheckInput exact,
                                                                 com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        return requireCheckedCandidate(exact, candidates.checkWorkflowTradeDecision(exact, lease));
    }

    static void authorizeWorkflowDecision(com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        if (!MarketingDraftWorkflowHandler.REVIEW.equals(lease.requireDelegatedOperation())
                || lease.authorizationContext().allowedOperations().contains("listing.read.all")) throw denied();
        lease.requireOperation(WRITE);
        lease.requireOperation("listing.read");
    }

    private DecisionReceipt decideReview(String id, DecisionRequest input, long actor, Runnable authorize,
            java.util.function.Function<ListingMarketingCandidateCheckInput, ListingMarketingCandidatePage.Item> check,
            SaleOrigin origin, String originalRun) {
        authorize.run();
        if (id == null || !id.matches(ID_PATTERN) || input == null || !validRequestId(input.requestId())
                || input.reviewId() == null || !input.reviewId().matches("mtr-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || input.revision() == null || input.revision() < 1 || input.contentDigest() == null
                || !input.contentDigest().matches("[a-f0-9]{64}") || input.decision() == null) throw invalid();

        String reason = input.reason();
        if (reason != null && (input.decision() != DecisionOutcome.REQUEST_CHANGES
                || reason.length() > 1000 || reason.codePointCount(0, reason.length()) > 500
                || reason.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                || reason.codePoints().anyMatch(Character::isISOControl))) throw invalid();
        String material = String.join("\n", "trade-marketing-decision:v2", id, input.reviewId(),
                input.revision().toString(), input.contentDigest(), input.decision().name());
        // 同一房源的不同原任务不能复用决定；工作流与直连请求各自保持原有幂等空间。
        if (origin != null) {
            requireConversionOrigin(id, actor, origin);
            material = String.join("\n", "supervised-trade-decision:v1", originalRun, origin.contentId(),
                    origin.revision().toString(), origin.contentHash(), material);
        }
        // 旧版无理由的请求仅可精确重放；新退回将原文与原审核一起绑定到请求号。
        byte[] hash = bytes(digest(reason == null ? material : String.join("\n", material, "return-reason", reason)));
        var prior = decisionByRequest(actor, input.requestId());
        if (prior != null) return decisionReplay(prior, hash, authorize);
        if (input.decision() == DecisionOutcome.REQUEST_CHANGES && reason == null) throw invalid();

        ReviewReceipt target;
        ListingMarketingCandidateCheckInput exact;
        long observedMs;
        try {
            target = exactReview(id, actor, input.revision());
            exact = decisionCandidate(target, readOwn(id, null, actor, authorize), input);
            if (decisionByReview(actor, id, input.revision()) != null) throw conflict();
            // 先查房源权威事实，拿到稿头锁后只做本地版本与来源复核。
            var checked = check.apply(exact);
            observedMs = observationMillis(checked);
            if (!checked.listingStatus().equals(target.listingStatus())
                    || observedMs != target.sourceObservedAt().toEpochMilli()) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
        } catch (AuthzException | RagException failure) {
            var committed = decisionByRequest(actor, input.requestId());
            if (committed != null) return decisionReplay(committed, hash, authorize);
            throw failure;
        }
        try {
            return Objects.requireNonNull(transaction.execute(tx -> {
                authorize.run();
                var head = readHead(id, actor, true);
                var repeated = decisionByRequest(actor, input.requestId());
                if (repeated != null) return decisionReplay(repeated, hash, authorize);
                if (origin != null) requireConversionOrigin(id, actor, origin);
                if (head.revision() != input.revision() || !head.ref().equals(exact.listingRef())
                        || !head.use().equals(exact.marketingUse())) throw conflict();
                var lockedTarget = exactReview(id, actor, input.revision());
                if (!target.equals(lockedTarget)
                        || !exact.equals(decisionCandidate(lockedTarget, readOwn(id, null, actor, authorize), input))) throw conflict();

                String decisionId = "mrc-" + UUID.randomUUID();
                long now = System.currentTimeMillis();
                jdbc.update("""
                        INSERT INTO marketing_trade_draft_decision
                            (decision_id,review_id,actor_user_id,request_id,request_hash,outcome,observed_ms,decided_ms)
                        VALUES (?,?,?,?,?,?,?,?)
                        """, decisionId, target.reviewId(), actor, input.requestId(), hash, input.decision().name(),
                        observedMs, now);
                // 退回理由和决定同事务落账，不让刷新读到只有决定、没有理由的新记录。
                if (reason != null) jdbc.update("""
                        INSERT INTO marketing_trade_draft_return_reason(decision_id,reason) VALUES (?,?)
                        """, decisionId, reason);
                authorize.run();
                return new DecisionReceipt(decisionId, target.reviewId(), id, target.revision(), target.contentDigest(),
                        target.marketingUse(), target.listingVersion(), target.basisRef(), input.decision(),
                        Instant.ofEpochMilli(observedMs), Instant.ofEpochMilli(now), false, reason);
            }));
        } catch (DuplicateKeyException race) {
            var committed = decisionByRequest(actor, input.requestId());
            if (committed != null) return decisionReplay(committed, hash, authorize);
            throw conflict();
        }
    }

    public DecisionReceipt readDecision(String id, long revision) {
        long actor = actor();
        if (id == null || !id.matches(ID_PATTERN) || revision < 1) throw invalid();
        var decision = decisionByReview(actor, id, revision);
        ensureActor(actor);
        if (decision == null) throw denied();
        return decision.receipt();
    }

    private static ListingMarketingCandidateCheckInput decisionCandidate(ReviewReceipt target, DraftView current,
                                                                         DecisionRequest input) {
        var exact = reviewCandidate(current, new SubmitRequest(input.requestId(), input.revision(), input.contentDigest()));
        if (!target.reviewId().equals(input.reviewId()) || !target.contentDigest().equals(input.contentDigest())
                || !target.listingRef().equals(exact.listingRef()) || !target.marketingUse().equals(exact.marketingUse())
                || !target.listingVersion().equals(exact.expectedListingVersion())
                || !target.basisRef().equals(exact.expectedBasisRef())) throw conflict();
        return exact;
    }

    private StoredDecision decisionByRequest(long actor, String requestId) {
        return jdbc.query(DECISION_SELECT + " AND d.request_id=?", TradeMarketingDraftService::decisionRow, actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private StoredDecision decisionByReview(long actor, String id, long revision) {
        return jdbc.query(DECISION_SELECT + " AND r.draft_id=? AND r.revision=?", TradeMarketingDraftService::decisionRow,
                actor, id, revision).stream().findFirst().orElse(null);
    }

    private static StoredDecision decisionRow(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        return new StoredDecision(new DecisionReceipt(row.getString(1), row.getString(2), row.getString(3),
                row.getLong(4), HexFormat.of().formatHex(row.getBytes(5)), row.getString(6), row.getString(7),
                row.getString(8), DecisionOutcome.valueOf(row.getString(9)), Instant.ofEpochMilli(row.getLong(10)),
                Instant.ofEpochMilli(row.getLong(11)), false, row.getString(13)), row.getBytes(12));
    }

    private ReviewReceipt exactReview(String id, long actor, long revision) {
        var stored = reviewByRevision(actor, id, revision);
        if (stored == null) throw denied();
        return stored.receipt();
    }

    private static DecisionReceipt decisionReplay(StoredDecision stored, byte[] hash, Runnable authorize) {
        authorize.run();
        if (!MessageDigest.isEqual(stored.requestHash(), hash)) throw conflict();
        return stored.receipt();
    }

    private static long observationMillis(ListingMarketingCandidatePage.Item item) {
        try {
            return Instant.parse(item.observedAt()).toEpochMilli();
        } catch (DateTimeParseException | ArithmeticException invalidEvidence) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    static ListingMarketingCandidateCheckInput reviewCandidate(DraftView draft, SubmitRequest input) {
        if (draft.revision() != input.revision() || !draft.contentDigest().equals(input.contentDigest())) throw conflict();
        if (!SHOWCASE.equals(draft.marketingUse()) && !CASE.equals(draft.marketingUse())) throw conflict();
        try {
            var exact = new ListingMarketingCandidateCheckInput(draft.listingRef(), draft.marketingUse(),
                    draft.listingVersion(), draft.basisRef());
            var template = template(exact.marketingUse());
            if (!template.title().equals(draft.title()) || !template.body().equals(draft.body())
                    || !contentDigest(exact, template).equals(draft.contentDigest())) throw conflict();
            return exact;
        } catch (IllegalArgumentException invalidStoredFacts) {
            throw conflict();
        }
    }

    ListingMarketingCandidatePage.Item checkCandidate(ListingMarketingCandidateCheckInput exact) {
        return requireCheckedCandidate(exact, candidates.check(exact));
    }

    private static ListingMarketingCandidatePage.Item requireCheckedCandidate(ListingMarketingCandidateCheckInput exact,
                                                                               ListingMarketingCandidatePage.Item checked) {
        if (checked == null || !checked.listingRef().equals(exact.listingRef()) || !checked.marketingUse().equals(exact.marketingUse())
                || !checked.listingVersion().equals(exact.expectedListingVersion()) || !checked.basisRef().equals(exact.expectedBasisRef())) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        return checked;
    }

    static boolean matchesFixedCaseDraft(ListingRef listing, String version, String basis, String title, String body,
                                         String expectedDigest) {
        try {
            var exact = new ListingMarketingCandidateCheckInput(listing, CASE, version, basis);
            var template = template(CASE);
            return template.title().equals(title) && template.body().equals(body)
                    && contentDigest(exact, template).equals(expectedDigest);
        } catch (IllegalArgumentException invalidStoredFacts) {
            return false;
        }
    }

    private static String contentDigest(ListingMarketingCandidateCheckInput exact, Template template) {
        return digest(String.join("\n", "trade-marketing-content:v2", exact.listingRef().sourceSystem(),
                exact.listingRef().sourceId(), exact.marketingUse(), exact.expectedListingVersion(), exact.expectedBasisRef(),
                template.title(), template.body()));
    }

    private StoredReview reviewByRequest(long actor, String requestId) {
        return jdbc.query(REVIEW_SELECT + " AND request_id=?", TradeMarketingDraftService::reviewRow, actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private StoredReview reviewByRevision(long actor, String id, long revision) {
        return jdbc.query(REVIEW_SELECT + " AND draft_id=? AND revision=?", TradeMarketingDraftService::reviewRow, actor, id, revision)
                .stream().findFirst().orElse(null);
    }

    private static StoredReview reviewRow(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        return new StoredReview(new ReviewReceipt(row.getString(1), row.getString(2), row.getLong(3),
                HexFormat.of().formatHex(row.getBytes(4)), new ListingRef(row.getString(5), row.getString(6)),
                row.getString(7), row.getString(8), row.getString(9), row.getString(10),
                Instant.ofEpochMilli(row.getLong(11)), Instant.ofEpochMilli(row.getLong(12)), "PENDING_REVIEW", false),
                row.getBytes(13));
    }

    private static ReviewReceipt reviewReplay(StoredReview stored, byte[] hash, Runnable authorize) {
        authorize.run();
        if (!MessageDigest.isEqual(stored.requestHash(), hash)) throw conflict();
        return stored.receipt();
    }

    private void verifySaleOrigin(SaleOrigin origin, ListingRef ref, long actor, boolean locked) {
        verifySaleRevision(origin, ref, readSaleHead(origin, actor, locked), locked);
    }

    private long readSaleHead(SaleOrigin origin, long actor, boolean locked) {
        var rows = jdbc.query("""
                SELECT current_revision FROM marketing_workflow_draft WHERE content_id=? AND owner_user_id=?
                """ + (locked ? " FOR UPDATE" : ""), (r, n) -> r.getLong(1), origin.contentId(), actor);
        if (rows.size() != 1) throw denied();
        return rows.get(0);
    }

    private void verifySaleRevision(SaleOrigin origin, ListingRef ref, long head, boolean locked) {
        if (head != origin.revision()) throw conflict();
        var rows = jdbc.query("""
                SELECT content_hash,draft_json,listing_snapshot_json FROM marketing_workflow_draft_revision
                WHERE content_id=? AND revision_no=?
                """ + (locked ? " FOR UPDATE" : ""), (r, n) -> {
            if (!origin.contentHash().equals(r.getString(1))) return false;
            try {
                var snapshot = mapper.readTree(r.getString(2)).path("listingSnapshot");
                var storedRef = snapshot.path("listingRef");
                var evidence = mapper.readTree(r.getString(3));
                return "ON_SALE".equals(snapshot.path("status").textValue())
                        && "ON_SALE".equals(evidence.path("listingStatus").textValue())
                        && ref.sourceSystem().equals(storedRef.path("sourceSystem").textValue())
                        && ref.sourceId().equals(storedRef.path("sourceId").textValue())
                        && ref.sourceId().equals(evidence.path("listingId").textValue());
            } catch (JsonProcessingException malformed) {
                return false;
            }
        }, origin.contentId(), origin.revision());
        if (!rows.equals(java.util.List.of(true))) throw conflict();
    }

    private Head readHead(String id, long actor, boolean locked) {
        var rows = jdbc.query("""
                SELECT source_system,source_id,marketing_use,current_revision FROM marketing_trade_draft
                WHERE actor_user_id=? AND draft_id=?
                """ + (locked ? " FOR UPDATE" : ""), (r, n) -> new Head(new ListingRef(r.getString(1), r.getString(2)),
                r.getString(3), r.getLong(4)), actor, id);
        if (rows.size() != 1) throw denied();
        return rows.get(0);
    }

    private static void ensureEditable(Head head, SaveRequest input) {
        if (!head.ref().equals(input.candidate().listingRef())
                || CASE.equals(head.use()) && !CASE.equals(input.candidate().marketingUse())) throw conflict();
    }

    private Stored byRequest(long actor, String requestId) {
        var rows = jdbc.query(REVISION_SELECT + """
                WHERE d.actor_user_id=? AND r.request_id=?
                """, TradeMarketingDraftService::row, actor, requestId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Stored row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        String oldId = r.getString(13);
        var origin = oldId == null ? null : new SaleOrigin(oldId, r.getLong(14), r.getString(15));
        String packetId = r.getString(16);
        var correction = packetId == null ? null : new CorrectionOrigin(packetId, r.getString(17), r.getLong(18));
        return new Stored(new DraftView(r.getString(1), r.getLong(2), new ListingRef(r.getString(3), r.getString(4)),
                r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9),
                HexFormat.of().formatHex(r.getBytes(10)), Instant.ofEpochMilli(r.getLong(11)), "DRAFT", false, origin, correction), r.getBytes(12));
    }

    private static DraftView replay(Stored stored, byte[] hash, Runnable authorize) {
        authorize.run();
        if (!MessageDigest.isEqual(hash, stored.requestHash())) throw conflict();
        return stored.view();
    }

    private static Template template(String use) {
        if (SHOWCASE.equals(use)) return new Template("签约样板·内部草稿",
                "历史签约流程示例，仅供内部草拟。本房源不作为在售房对外宣传，不接受购买咨询或带看预约。");
        return new Template("已成交案例·内部草稿",
                "历史成交与过户流程示例，仅供内部草拟。本房源已完成过户，不在售、不接受购买咨询或带看预约。");
    }

    static long actor() {
        AuthzRequestScope.requireOperation(WRITE);
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read");
        return AuthzRequestScope.actorId();
    }
    static void ensureActor(long actor) { if (actor() != actor) throw denied(); }
    private static long reviewer() {
        AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.REVIEW);
        return actor();
    }
    private static void ensureReviewer(long actor) { if (reviewer() != actor) throw denied(); }
    private static boolean validRequestId(String id) { return id != null && id.matches("[A-Za-z0-9._:-]{1,96}"); }
    private static String digest(String content) { return AuthzCanonicalHash.bodyHash(content.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] bytes(String hash) { return HexFormat.of().parseHex(hash); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record SaveRequest(String requestId,String draftId,Long expectedRevision,ListingMarketingCandidateCheckInput candidate,
                              MarketingHrTradeContinuation.Request handoff) {
        public SaveRequest(String requestId,String draftId,Long expectedRevision,ListingMarketingCandidateCheckInput candidate) {
            this(requestId,draftId,expectedRevision,candidate,null);
        }
    }
    public record ConvertRequest(String requestId, SaleOrigin origin, ListingMarketingCandidateCheckInput candidate) { }
    public record CorrectionRequest(String requestId, String findingId, ListingMarketingCandidateCheckInput candidate) { }
    public record CorrectionOrigin(String packetId, String findingId, long revision) { }
    private record CorrectionSource(CorrectionOrigin origin, String digest) { }
    private record CorrectionContext(CorrectionSource source, ListingMarketingCandidateCheckInput originalEvidence) { }
    public record SaleOrigin(String contentId, Long revision, String contentHash) { }
    public record DraftView(String draftId, long revision, ListingRef listingRef, String marketingUse, String listingVersion,
                            String basisRef, String title, String body, String contentDigest, Instant savedAt, String status,
                            boolean publishable, @JsonInclude(JsonInclude.Include.NON_NULL) SaleOrigin saleOrigin,
                            @JsonInclude(JsonInclude.Include.NON_NULL) CorrectionOrigin correctionOrigin) { }
    public record Continuation(String draftId, long revision, String status,
                               @JsonInclude(JsonInclude.Include.NON_NULL) ListingMarketingCandidateCheckInput candidate) { }
    public record SubmitRequest(String requestId, Long revision, String contentDigest) { }
    public record ReviewReceipt(String reviewId, String draftId, long revision, String contentDigest, ListingRef listingRef,
                                String marketingUse, String listingVersion, String basisRef, String listingStatus,
                                Instant sourceObservedAt, Instant submittedAt, String status, boolean publishable) { }

    public record PendingReviewPage(List<PendingReview> items, int page, int pageSize, boolean hasMore) { }
    public record PendingReview(String kind, String reviewId, String draftId, long revision, String contentDigest,
                                String marketingUse, String title, Instant submittedAt, String status,
                                String draftPath, String reviewPath, String decisionPath, String decisionReceiptPath,
                                boolean publishable) { }

    public enum DecisionOutcome { APPROVE_INTERNAL, REQUEST_CHANGES }
    public record DecisionRequest(String requestId, String reviewId, Long revision, String contentDigest,
                                  DecisionOutcome decision, String reason) { }
    public record DecisionReceipt(String decisionId, String reviewId, String draftId, long revision, String contentDigest,
                                  String marketingUse, String listingVersion, String basisRef, DecisionOutcome decision,
                                  Instant sourceObservedAt, Instant decidedAt, boolean publishable,
                                  @JsonInclude(JsonInclude.Include.NON_NULL) String reason) { }

    private record StoredDecision(DecisionReceipt receipt, byte[] requestHash) { }
    private record StoredReview(ReviewReceipt receipt, byte[] requestHash) { }
    private record Template(String title, String body) { }
    private record Head(ListingRef ref, String use, long revision) { }
    private record Stored(DraftView view, byte[] requestHash) { }
}
