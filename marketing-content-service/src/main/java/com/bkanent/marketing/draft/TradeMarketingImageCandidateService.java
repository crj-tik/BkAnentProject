package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.marketing.imagelabel.AiImageLabelService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class TradeMarketingImageCandidateService {
    private static final String UUID_PATTERN = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final String SELECT = """
            SELECT candidate_id,draft_id,revision,content_digest,image_uuid,image_revision,image_hash,marketing_use,
                   listing_version,basis_ref,saved_ms,request_hash
            FROM marketing_trade_image_candidate WHERE actor_user_id=?
            """;
    private static final String PACKET_SELECT = """
            SELECT p.packet_id,p.candidate_id,p.draft_id,p.revision,c.content_digest,c.image_uuid,c.image_revision,
                   c.image_hash,c.marketing_use,c.listing_version,c.basis_ref,p.preview_hash,p.source_observed_ms,
                   p.saved_ms,p.request_hash
            FROM marketing_trade_image_review_packet p JOIN marketing_trade_image_candidate c
              ON c.candidate_id=p.candidate_id AND c.actor_user_id=p.actor_user_id
                 AND c.draft_id=p.draft_id AND c.revision=p.revision
            WHERE p.actor_user_id=?
            """;
    private final JdbcTemplate jdbc;
    private final TradeMarketingDraftService drafts;
    private final ReviewedImageArtifacts artifacts;
    private final TransactionTemplate tx;
    private final TradeMarketingImageGroupLedger imageGroups;
    private final TradeMarketingImageGroupSubmissionLedger groupSubmissions;
    private final TradeCaseGroupRightSubject groupRightsSubject;

    public TradeMarketingImageCandidateService(JdbcTemplate jdbc, TradeMarketingDraftService drafts,
                                               PlatformTransactionManager transactionManager, ReviewedImageArtifacts artifacts) {
        this.jdbc = jdbc;
        this.drafts = drafts;
        this.artifacts = artifacts;
        this.tx = new TransactionTemplate(transactionManager);
        this.imageGroups = new TradeMarketingImageGroupLedger(jdbc);
        this.groupSubmissions = new TradeMarketingImageGroupSubmissionLedger(jdbc);
        this.groupRightsSubject = new TradeCaseGroupRightSubject(jdbc);
    }

    public Receipt nominate(String id, Nomination input) {
        long actor = TradeMarketingDraftService.actor();
        if (!matches(id, "mtd-" + UUID_PATTERN) || input == null || !matches(input.requestId(), "[A-Za-z0-9._:-]{1,96}")
                || input.revision() == null || input.revision() < 1 || !matches(input.contentDigest(), "[a-f0-9]{64}")
                || !matches(input.imageUuid(), UUID_PATTERN) || input.imageVersion() == null || input.imageVersion() < 1
                || !matches(input.imageHash(), "[a-f0-9]{64}")
                || !("SHOWCASE".equals(input.marketingUse()) || "COMPLETED_CASE".equals(input.marketingUse()))) throw invalid();

        byte[] hash = HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n",
                "trade-private-image-candidate:v1", id, input.revision().toString(), input.contentDigest(),
                input.marketingUse(), input.imageUuid(), input.imageVersion().toString(), input.imageHash())
                .getBytes(StandardCharsets.UTF_8)));
        var prior = byRequest(actor, input.requestId());
        if (prior != null) return replay(prior, hash, actor);

        var revision = new TradeMarketingDraftService.SubmitRequest(input.requestId(), input.revision(), input.contentDigest());
        try {
            var exact = TradeMarketingDraftService.reviewCandidate(drafts.read(id, null), revision);
            if (!exact.marketingUse().equals(input.marketingUse())) throw conflict();
            ensureOpen(id, input.revision(), actor);
            long listingId = exactListingId(exact.listingRef());
            verifyImage(input, actor, listingId, false);
            // Source proof is obtained without holding either the draft or image locks.
            drafts.checkCandidate(exact);
            return Objects.requireNonNull(tx.execute(status -> {
                TradeMarketingDraftService.ensureActor(actor);
                var head = jdbc.query("""
                        SELECT current_revision FROM marketing_trade_draft WHERE draft_id=? AND actor_user_id=? FOR UPDATE
                        """, (rs, n) -> rs.getLong(1), id, actor);
                if (head.size() != 1) throw denied();
                var repeated = byRequest(actor, input.requestId());
                if (repeated != null) return replay(repeated, hash, actor);
                if (!head.get(0).equals(input.revision())
                        || !exact.equals(TradeMarketingDraftService.reviewCandidate(drafts.read(id, null), revision))) throw conflict();
                ensureOpen(id, input.revision(), actor);
                // Resolve origin before locking its publication, as the library editor does.
                verifyImage(input, actor, listingId, true);
                String candidate = "mti-" + UUID.randomUUID();
                long now = System.currentTimeMillis();
                jdbc.update("""
                        INSERT INTO marketing_trade_image_candidate(candidate_id,draft_id,revision,actor_user_id,
                            request_id,request_hash,content_digest,image_uuid,image_revision,image_hash,
                            marketing_use,listing_version,basis_ref,saved_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, candidate, id, input.revision(), actor, input.requestId(), hash,
                        HexFormat.of().parseHex(input.contentDigest()), input.imageUuid(), input.imageVersion(), input.imageHash(),
                        input.marketingUse(), exact.expectedListingVersion(), exact.expectedBasisRef(), now);
                TradeMarketingDraftService.ensureActor(actor);
                return receipt(candidate, id, input.revision(), input.contentDigest(), input.imageUuid(), input.imageVersion(),
                        input.imageHash(), input.marketingUse(), exact.expectedListingVersion(), exact.expectedBasisRef(), now);
            }));
        } catch (AuthzException | RagException | DuplicateKeyException failure) {
            var committed = byRequest(actor, input.requestId());
            if (committed != null) return replay(committed, hash, actor);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    public Receipt read(String id, String candidate) {
        long actor = TradeMarketingDraftService.actor();
        return read(id, candidate, actor, () -> TradeMarketingDraftService.ensureActor(actor));
    }

    private Receipt read(String id, String candidate, long actor, Runnable authorize) {
        if (!matches(id, "mtd-" + UUID_PATTERN) || !matches(candidate, "mti-" + UUID_PATTERN)) throw invalid();
        var row = jdbc.query(SELECT + " AND draft_id=? AND candidate_id=?", TradeMarketingImageCandidateService::row,
                actor, id, candidate).stream().findFirst().orElseThrow(TradeMarketingImageCandidateService::denied);
        authorize.run();
        return row.receipt();
    }

    public Preview preview(String id, String candidateId) {
        long actor = TradeMarketingDraftService.actor();
        var prepared = renderCurrent(id, candidateId, actor);
        return Objects.requireNonNull(tx.execute(status -> {
            validateLocked(prepared, actor);
            return prepared.preview();
        }));
    }

    // 私有审前证据，不复用单图送审包、审核状态或发布资格。
    public GroupReceipt freezeImageGroup(String id, GroupRequest input) {
        long actor = TradeMarketingDraftService.actor();
        if (!matches(id, "mtd-" + UUID_PATTERN) || input == null || input.revision() < 1
                || !matches(input.requestId(), "[A-Za-z0-9._:-]{1,96}")
                || !matches(input.contentDigest(), "[a-f0-9]{64}") || input.images() == null
                || input.images().size() != 2 || input.images().stream().anyMatch(image -> !validGroupImage(image))) {
            throw invalid();
        }
        var a = input.images().get(0);
        var b = input.images().get(1);
        if (a.candidateId().equals(b.candidateId()) || a.imageUuid().equals(b.imageUuid())) throw invalid();
        var prior = imageGroups.byRequest(actor, input.requestId());
        if (prior != null) return groupReplay(id, input, actor, prior);

        try {
            var first = prepareGroupImage(id, input, a, actor);
            var second = prepareGroupImage(id, input, b, actor);
            if (!first.exact().equals(second.exact())) throw conflict();
            // 第二张渲染期间成交依据可能失效，写入前复核共有的权威事实。
            drafts.checkCandidate(first.exact());
            var scope = new TradeMarketingImageGroupLedger.Scope(actor, id, input.revision(), input.contentDigest(),
                    first.candidate().listingVersion(), first.candidate().basisRef());

            return Objects.requireNonNull(tx.execute(status -> {
                lockOwnerHead(id, actor);
                var repeated = imageGroups.byRequest(actor, input.requestId());
                if (repeated != null) return groupReplay(id, input, actor, repeated);
                // 具名内部确认和原授权同事务写入；持原稿头锁做当前读，不能改同版原图顺序或追加并行图组。
                if (internalCaseMq != null && !jdbc.queryForList("""
                        SELECT confirmation_id FROM marketing_trade_image_group_confirmation
                        WHERE draft_id=? AND revision=? AND actor_user_id=? AND request_id LIKE 'hr-mq-internal:%'
                        FOR UPDATE
                        """, String.class, id, input.revision(), actor).isEmpty()) throw conflict();
                // 所有外部读取已完成；写锁按图片 UUID 顺序，与用户选图展示顺序无关。
                for (var prepared : List.of(first, second).stream()
                        .sorted(java.util.Comparator.comparing(value -> value.candidate().imageUuid())).toList()) {
                    validateLockedAfterHead(prepared, actor, () -> TradeMarketingDraftService.ensureActor(actor));
                }
                var evidence = imageGroups.insert(input.requestId(), scope,
                        new TradeMarketingImageGroupLedger.Entry(a, first.preview().png()),
                        new TradeMarketingImageGroupLedger.Entry(b, second.preview().png()));
                TradeMarketingDraftService.ensureActor(actor);
                return evidence.receipt();
            }));
        } catch (AuthzException | RagException | DuplicateKeyException failure) {
            var committed = imageGroups.byRequest(actor, input.requestId());
            if (committed != null) return groupReplay(id, input, actor, committed);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    public GroupSubmissionReceipt submitImageGroup(String id, String groupId, GroupSubmissionRequest input) {
        long actor = TradeMarketingDraftService.actor();
        if (input == null || !matches(input.requestId(), "[A-Za-z0-9._:-]{1,96}")) throw invalid();
        return submitImageGroup(id, groupId, input, actor, () -> TradeMarketingDraftService.ensureActor(actor),
                drafts::checkCandidate, null);
    }

    GroupSubmissionReceipt submitWorkflowConversionGroup(String id, String groupId, GroupSubmissionRequest input,
            String originalRun, TradeMarketingDraftService.SaleOrigin origin,
            com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        if (input == null || !TradeMarketingDraftService.validSaleOrigin(origin)
                || !matches(input.requestId(), "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !matches(originalRun, "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw invalid();
        long actor = Long.parseLong(lease.authorizationContext().actorId());
        // 内部键绑定原运行且不能从公开直连接口传入；同一工作重放只能采用原确切图组。
        String key = "supervised-group-review|" + token(String.join("\n", "trade-group-submit:v1", originalRun, input.requestId()));
        var exact = new GroupSubmissionRequest(key, input.revision(), input.contentDigest(), input.groupHash(), input.confirmSubmit());
        return submitImageGroup(id, groupId, exact, actor, () -> TradeMarketingDraftService.authorizeWorkflowWrite(lease),
                source -> drafts.checkWorkflowTradeReview(source, lease), origin);
    }

    private GroupSubmissionReceipt submitImageGroup(String id, String groupId, GroupSubmissionRequest input,
            long actor, Runnable authorize, java.util.function.Consumer<ListingMarketingCandidateCheckInput> check,
            TradeMarketingDraftService.SaleOrigin origin) {
        authorize.run();
        if (!matches(id, "mtd-" + UUID_PATTERN) || !matches(groupId, "mtg-" + UUID_PATTERN)
                || !input.confirmSubmit() || input.revision() < 1 || !matches(input.contentDigest(), "[a-f0-9]{64}")
                || !matches(input.groupHash(), "[a-f0-9]{64}")) throw invalid();

        // 同房不等于同工作；只有服务端认定的来源才允许打开这份转换稿。
        if (origin != null) drafts.requireConversionOrigin(id, actor, origin);
        var group = ownedImageGroup(id, groupId, actor, authorize).receipt();
        if (input.revision() != group.revision() || !input.contentDigest().equals(group.contentDigest())
                || !input.groupHash().equals(group.groupHash())) throw conflict();
        var prior = groupSubmissions.byRequest(actor, input.requestId());
        if (prior != null) return checkedGroupSubmission(group, prior, authorize);

        try {
            var candidate = read(id, group.images().get(0).candidateId(), actor, authorize);
            var source = previewCandidate(candidate, actor, authorize);
            // 事务外查真实成交依据；持同一稿头锁后再确认来源、稿版、两份原冻结证据和权限。
            check.accept(source);
            return Objects.requireNonNull(tx.execute(status -> {
                lockOwnerHead(id, actor, authorize);
                if (origin != null) drafts.requireConversionOrigin(id, actor, origin);
                var repeated = groupSubmissions.byRequest(actor, input.requestId());
                if (repeated != null) return checkedGroupSubmission(group, repeated, authorize);
                if (!group.equals(ownedImageGroup(id, groupId, actor, authorize).receipt())) throw conflict();
                ensureOpen(id, group.revision(), actor);
                if (TradeMarketingImageGroupSubmissionLedger.exists(jdbc, id, actor, group.revision())
                        || jdbc.queryForObject("""
                        SELECT COUNT(*) FROM marketing_trade_image_review_packet
                        WHERE draft_id=? AND actor_user_id=? AND revision=?
                        """, Long.class, id, actor, group.revision()) != 0) throw conflict();
                // 与直连双图、单图和文案共用锁和账本，不从工作入口再建一份送审记录。
                validateCurrentGroupImages(group, source, actor, authorize);
                var receipt = groupSubmissions.insert(actor, input.requestId(), group);
                authorize.run();
                return receipt;
            }));
        } catch (AuthzException | RagException | DuplicateKeyException failure) {
            authorize.run();
            if (origin != null) drafts.requireConversionOrigin(id, actor, origin);
            var committed = groupSubmissions.byRequest(actor, input.requestId());
            if (committed != null) return checkedGroupSubmission(group, committed, authorize);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    public GroupSubmissionView readImageGroupSubmission(String id, String groupId) {
        long actor = TradeMarketingDraftService.actor();
        var group = ownedImageGroup(id, groupId).receipt();
        var receipt = groupSubmissions.byGroup(actor, id, groupId);
        boolean current = drafts.read(id, null).revision() == group.revision();
        var confirmation = receipt == null ? null : groupSubmissions.confirmationBySubmission(actor, receipt.submissionId());
        var decision = receipt == null ? null : groupSubmissions.decisionBySubmission(actor, receipt.submissionId());
        TradeMarketingDraftService.ensureActor(actor);
        // 原提交回执不改变；只显示当前内部处理状态，不当作发布资格。
        String state = receipt == null ? "NOT_SUBMITTED" : !current ? "HISTORICAL_SUBMISSION"
                : decision != null && decision.returned() ? "INTERNAL_DEIDENTIFICATION_CHANGES_REQUESTED"
                : confirmation == null ? "AWAITING_REVIEW_ROUTING" : "INTERNAL_DEIDENTIFICATION_CONFIRMED";
        return new GroupSubmissionView(groupId, current, state,
                receipt == null ? null : checkedGroupSubmission(group, receipt), false);
    }

    public List<GroupReviewTask> currentImageGroupReviewTasks(String id) {
        long actor = TradeMarketingImageFindingService.reviewer();
        if (!matches(id, "mtd-" + UUID_PATTERN)) throw invalid();
        drafts.read(id, null);
        var pending = groupSubmissions.findCurrentReviewTask(actor, id);
        ensureGroupReviewer(actor);
        return pending == null ? List.of() : List.of(pending);
    }

    public GroupReviewReadiness imageGroupReviewReadiness(String id, String groupId, String submissionId, String groupHash) {
        long actor = TradeMarketingImageFindingService.reviewer();
        if (!matches(submissionId, "mgs-" + UUID_PATTERN) || !matches(groupHash, "[a-f0-9]{64}")) throw invalid();
        var group = ownedImageGroup(id, groupId).receipt();
        var submitted = groupSubmissions.byGroup(actor, id, groupId);
        if (submitted == null || !submissionId.equals(submitted.submissionId()) || !groupHash.equals(group.groupHash())) {
            throw conflict();
        }
        checkedGroupSubmission(group, submitted);
        var source = previewCandidate(read(id, group.images().get(0).candidateId()));
        var checkedSource = drafts.checkCandidate(source);

        // 待办列表只作提示。进入确切组时重新核权威成交事实，并在稿头锁内核对两张冻结图。
        return Objects.requireNonNull(tx.execute(status -> {
            lockOwnerHead(id, actor);
            var current = validateCurrentReviewTarget(actor, group, submitted, source);
            return new GroupReviewReadiness(current, group.contentDigest(), groupPreviewHashes(group), checkedSource.observedAt(),
                    "READY_FOR_OWNER_INTERNAL_REVIEW", false);
        }));
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.marketing.campaign.MarketingHrInternalCaseMq internalCaseMq;

    public GroupConfirmationReceipt confirmImageGroupInternally(String id, String groupId, GroupConfirmationRequest command) {
        long actor = TradeMarketingImageFindingService.reviewer();
        if (command == null || !command.humanReviewedDeidentification()
                || !matches(command.requestId(), "[A-Za-z0-9._:-]{1,96}")) throw invalid();
        var route=command.internalMq();
        if(command.requestId().startsWith("hr-mq-internal:")||route!=null&&internalCaseMq==null)throw denied();
        String key=route==null?command.requestId():"hr-mq-internal:"+AuthzCanonicalHash.bodyHash(
            (command.requestId()+"\n"+route.departmentId()+"\n"+route.operatorUserId()+"\n"+route.reviewerUserId())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var saved=decideGroup(id,groupId,key,command.submissionId(),command.revision(),command.contentDigest(),command.groupHash(),
            command.previewSha256(),null,actor,()->ensureGroupReviewer(actor),drafts::checkCandidate,null,route).confirmation();
        return route==null?saved:saved.withInternalReview("mgi-"+saved.confirmationId().substring(4));
    }

    public GroupFindingReceipt returnImageGroupInternally(String id, String groupId, GroupFindingRequest command) {
        long actor = TradeMarketingImageFindingService.reviewer();
        if (command == null || !command.confirmReturn() || command.reason() == null
                || !matches(command.requestId(), "[A-Za-z0-9._:-]{1,96}")) throw invalid();
        return decideGroup(id, groupId, command.requestId(), command.submissionId(), command.revision(),
                command.contentDigest(), command.groupHash(), command.previewSha256(), command.reason(), actor,
                () -> ensureGroupReviewer(actor), drafts::checkCandidate, null).finding();
    }

    GroupInternalDecision decideWorkflowConversionGroup(String id, String groupId, String requestId, String submissionId,
            long revision, String contentDigest, String groupHash, List<String> previews,
            TradeMarketingImageFindingService.FindingReason reason, String originalRun,
            TradeMarketingDraftService.SaleOrigin origin, com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        if (!TradeMarketingDraftService.validSaleOrigin(origin) || !matches(requestId, "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !matches(originalRun, "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw invalid();
        long actor = Long.parseLong(lease.authorizationContext().actorId());
        // 确认与退回共享工作键，且不能从直连入口伪装成原任务重放。
        String key = "supervised-group-decision|" + token(String.join("\n", "trade-group-decision:v1", originalRun, requestId));
        return decideGroup(id, groupId, key, submissionId, revision, contentDigest, groupHash, previews, reason, actor,
                () -> TradeMarketingDraftService.authorizeWorkflowDecision(lease),
                source -> drafts.checkWorkflowTradeDecision(source, lease), origin);
    }

    private GroupInternalDecision decideGroup(String id, String groupId, String key, String submissionId, long revision,
            String contentDigest, String groupHash, List<String> previews, TradeMarketingImageFindingService.FindingReason reason,
            long actor, Runnable authorize, java.util.function.Consumer<ListingMarketingCandidateCheckInput> check,
            TradeMarketingDraftService.SaleOrigin origin) {
        return decideGroup(id,groupId,key,submissionId,revision,contentDigest,groupHash,previews,reason,actor,authorize,check,origin,null);
    }
    private GroupInternalDecision decideGroup(String id,String groupId,String key,String submissionId,long revision,
            String contentDigest,String groupHash,List<String> previews,TradeMarketingImageFindingService.FindingReason reason,
            long actor,Runnable authorize,java.util.function.Consumer<ListingMarketingCandidateCheckInput> check,
            TradeMarketingDraftService.SaleOrigin origin,com.bkanent.marketing.campaign.MarketingHrInternalCaseMq.GroupRoute route) {
        authorize.run();
        if (revision < 1 || !matches(submissionId, "mgs-" + UUID_PATTERN) || !matches(contentDigest, "[a-f0-9]{64}")
                || !matches(groupHash, "[a-f0-9]{64}") || previews == null || previews.size() != 2
                || previews.stream().anyMatch(hash -> !matches(hash, "[a-f0-9]{64}"))) throw invalid();
        if (origin != null) drafts.requireConversionOrigin(id, actor, origin);
        var group = ownedImageGroup(id, groupId, actor, authorize).receipt();
        var submitted = groupSubmissions.byGroup(actor, id, groupId);
        checkGroupDecisionEvidence(group, submitted, submissionId, revision, contentDigest, groupHash, previews, authorize);
        var prior = groupDecisionReplay(actor, key, group, submitted, reason, authorize);
        if (prior != null) return prior;

        try {
            var source = previewCandidate(read(id, group.images().get(0).candidateId(), actor, authorize), actor, authorize);
            // 先在事务外核验过户来源，再锁原稿，重查授权、双图和待办状态。
            check.accept(source);
            return Objects.requireNonNull(tx.execute(status -> {
                lockOwnerHead(id, actor, authorize);
                if (origin != null) drafts.requireConversionOrigin(id, actor, origin);
                var replay = groupDecisionReplay(actor, key, group, submitted, reason, authorize);
                if (replay != null) return replay;
                validateCurrentReviewTarget(actor, group, submitted, source, authorize);
                // 两个动作共用一个决定占位，只能留下其一，不变动任何用权或外部状态。
                if (reason != null) {
                    var saved = groupSubmissions.insertReturn(actor, key, submitted.submissionId(), reason.name());
                    return new GroupInternalDecision(null, groupFindingReplay(group, submitted, reason, saved, authorize));
                }
                var confirmed = groupSubmissions.insertConfirmation(actor, key, submitted, previews);
                if(route!=null)internalCaseMq.recordGroupAuthor(new TradeCaseGroupRightSubject.Target(
                    id,revision,groupId,groupHash,submissionId,confirmed.confirmationId()),route);
                authorize.run();
                return new GroupInternalDecision(confirmed, null);
            }));
        } catch (AuthzException | RagException | DuplicateKeyException failure) {
            authorize.run();
            if (origin != null) drafts.requireConversionOrigin(id, actor, origin);
            var committed = groupDecisionReplay(actor, key, group, submitted, reason, authorize);
            if (committed != null) return committed;
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    private GroupInternalDecision groupDecisionReplay(long actor, String key, GroupReceipt group,
            GroupSubmissionReceipt submitted, TradeMarketingImageFindingService.FindingReason reason,
            Runnable authorize) {
        authorize.run();
        if (reason == null) {
            var confirmation = groupSubmissions.confirmationByRequest(actor, key);
            if (confirmation != null) {
                return new GroupInternalDecision(checkedGroupConfirmation(group, submitted, confirmation, authorize), null);
            }
            if (groupSubmissions.decisionByRequest(actor, key) != null) throw conflict();
        } else {
            var finding = groupSubmissions.decisionByRequest(actor, key);
            if (finding != null) {
                return new GroupInternalDecision(null, groupFindingReplay(group, submitted, reason, finding, authorize));
            }
            if (groupSubmissions.confirmationByRequest(actor, key) != null) throw conflict();
        }
        return null;
    }

    record GroupInternalDecision(GroupConfirmationReceipt confirmation, GroupFindingReceipt finding) { }

    public GroupFindingView readImageGroupFinding(String id, String groupId) {
        long actor = TradeMarketingImageFindingService.reviewer();
        var group = ownedImageGroup(id, groupId).receipt();
        var submitted = groupSubmissions.byGroup(actor, id, groupId);
        var saved = submitted == null ? null : groupSubmissions.decisionBySubmission(actor, submitted.submissionId());
        boolean current = drafts.read(id, null).revision() == group.revision();
        ensureGroupReviewer(actor);
        if (saved == null || !saved.returned()) return new GroupFindingView(groupId, current, "NO_INTERNAL_FINDING", null, false);
        checkedGroupSubmission(group, submitted);
        var receipt = groupFindingReceipt(group, submitted, saved);
        return new GroupFindingView(groupId, current, current ? receipt.status() : "HISTORICAL_INTERNAL_FINDING",
                receipt, false);
    }

    private static GroupFindingReceipt groupFindingReplay(GroupReceipt group, GroupSubmissionReceipt submitted,
            TradeMarketingImageFindingService.FindingReason reason, TradeMarketingImageGroupSubmissionLedger.DecisionSlot saved,
            Runnable authorize) {
        authorize.run();
        // 同键恢复的是原退回原因及原组，不能替换原因或改成确认。
        if (!saved.returned() || !submitted.submissionId().equals(saved.submissionId())
                || !reason.name().equals(saved.reason())) throw conflict();
        return groupFindingReceipt(group, submitted, saved);
    }

    private static GroupFindingReceipt groupFindingReceipt(GroupReceipt group, GroupSubmissionReceipt submitted,
                                             TradeMarketingImageGroupSubmissionLedger.DecisionSlot saved) {
        var reason = TradeMarketingImageFindingService.FindingReason.valueOf(saved.reason());
        String advice = reason == TradeMarketingImageFindingService.FindingReason.COMBINED_IDENTIFICATION_RISK
                ? "按整组照片及正文移除可组合定位的线索，另存新修订后重新确认两张预览并送审。"
                : reason.instruction();
        return new GroupFindingReceipt(saved.id(), submitted.submissionId(), group.groupId(), group.draftId(),
                group.revision(), group.groupHash(), group.contentDigest(), groupPreviewHashes(group), reason,
                advice, saved.decidedAt(), "INTERNAL_DEIDENTIFICATION_CHANGES_REQUESTED", false);
    }

    private static void checkGroupDecisionEvidence(GroupReceipt group, GroupSubmissionReceipt submitted,
            String submissionId, long revision, String contentDigest, String groupHash, List<String> previewHashes, Runnable authorize) {
        if (submitted == null || !submitted.submissionId().equals(submissionId)
                || group.revision() != revision || !group.groupHash().equals(groupHash)
                || !group.contentDigest().equals(contentDigest) || !groupPreviewHashes(group).equals(previewHashes)) throw conflict();
        checkedGroupSubmission(group, submitted, authorize);
    }

    public GroupSourceReceipt verifyImageGroupSource(String id, String groupId, GroupSourceRequest request) {
        long actor = TradeMarketingDraftService.actor();
        if (request == null || !request.confirmRefresh()
                || !matches(id, "mtd-" + UUID_PATTERN) || !matches(groupId, "mtg-" + UUID_PATTERN)
                || !matches(request.requestId(), "[A-Za-z0-9._:-]{1,96}") || request.revision() < 1
                || !matches(request.groupHash(), "[a-f0-9]{64}")
                || !matches(request.submissionId(), "mgs-" + UUID_PATTERN)
                || !matches(request.confirmationId(), "mgc-" + UUID_PATTERN)) throw invalid();
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Group verification must not call Listing in a transaction");
        }
        var target = new TradeCaseGroupRightSubject.Target(id, request.revision(), groupId, request.groupHash(),
                request.submissionId(), request.confirmationId());
        var initial = Objects.requireNonNull(tx.execute(txStatus -> {
            var subject = currentSourceGroup(actor, target);
            byte[] digest = TradeCaseGroupRightSubject.sourceHash(actor, target, subject);
            return new GroupSourceRead(subject, recoverGroupSource(actor, target, request.requestId(), digest));
        }));
        if (initial.replayed() != null) return initial.replayed();

        var subject = initial.subject();
        var exact = new ListingMarketingCandidateCheckInput(new ListingRef("legacy-local", Long.toString(subject.listingId())),
                "COMPLETED_CASE", subject.listingVersion(), subject.basisRef());
        // 以本次服务端 RPC 开始计时。Listing 的 observedAt 是过户业务发生时间，不是本次核验时点。
        long started = System.currentTimeMillis();
        var result = drafts.checkCandidate(exact);
        if (!"SOLD".equals(result.listingStatus())) throw conflict();
        long checked = System.currentTimeMillis();
        long expires = started + 30_000L;
        if (checked < started || checked >= expires) throw conflict();

        return Objects.requireNonNull(tx.execute(txStatus -> {
            // RPC 不持稿件锁；回来后核当前稿、确认决定、两张图版与冻结字节，才允许存确切回执。
            var current = currentSourceGroup(actor, target);
            if (!current.equals(subject) || System.currentTimeMillis() >= expires) throw conflict();
            byte[] digest = TradeCaseGroupRightSubject.sourceHash(actor, target, current);
            var replayed = recoverGroupSource(actor, target, request.requestId(), digest);
            if (replayed != null) return replayed;
            String proofId = "mgl-" + UUID.randomUUID();
            try {
                if (jdbc.update("""
                        INSERT INTO marketing_trade_image_group_source_proof(proof_id,confirmation_id,actor_user_id,
                            request_id,evidence_hash,checked_ms,expires_ms) VALUES(?,?,?,?,?,?,?)
                        """, proofId, target.confirmationId(), actor, request.requestId(), digest, checked, expires) != 1) {
                    throw conflict();
                }
            } catch (DuplicateKeyException reusedKey) {
                // 同一作者把键用于另一组所产生的竞争不能覆盖原凭据。
                throw conflict();
            }
            TradeMarketingDraftService.ensureActor(actor);
            if (System.currentTimeMillis() >= expires) throw conflict();
            return groupSourceReceipt(proofId, target, checked, expires);
        }));
    }

    private TradeCaseGroupRightSubject.Subject currentSourceGroup(long actor, TradeCaseGroupRightSubject.Target target) {
        TradeMarketingDraftService.ensureActor(actor);
        var subject = groupRightsSubject.lockOwnerSource(actor, target);
        // 非作者、退回、旧稿、错图版均不给出权威核验；没有通用角色代查能力。
        if (subject == null) throw denied();
        return subject;
    }

    private GroupSourceReceipt recoverGroupSource(long actor, TradeCaseGroupRightSubject.Target target, String requestId,
                                                  byte[] digest) {
        return jdbc.query("""
                SELECT proof_id,confirmation_id,evidence_hash,checked_ms,expires_ms
                FROM marketing_trade_image_group_source_proof WHERE actor_user_id=? AND request_id=?
                """, rs -> {
            if (!rs.next()) return null;
            long expires = rs.getLong(5);
            // 重放只恢复原回执；过期后须换请求号做一次真的 Listing 核验。
            if (!target.confirmationId().equals(rs.getString(2)) || !MessageDigest.isEqual(digest, rs.getBytes(3))
                    || expires <= System.currentTimeMillis()) throw conflict();
            return groupSourceReceipt(rs.getString(1), target, rs.getLong(4), expires);
        }, actor, requestId);
    }

    private static GroupSourceReceipt groupSourceReceipt(String proofId, TradeCaseGroupRightSubject.Target target,
                                                          long checked, long expires) {
        return new GroupSourceReceipt(proofId, target.groupId(), target.confirmationId(), Instant.ofEpochMilli(checked),
                Instant.ofEpochMilli(expires), "LISTING_TRANSFER_VERIFIED", false);
    }

    private record GroupSourceRead(TradeCaseGroupRightSubject.Subject subject, GroupSourceReceipt replayed) { }
    public record GroupSourceRequest(String requestId, long revision, String groupHash, String submissionId,
                                     String confirmationId, boolean confirmRefresh) { }
    public record GroupSourceReceipt(String proofId, String groupId, String confirmationId, Instant checkedAt,
                                     Instant expiresAt, String status, boolean publishable) { }

    public GroupConfirmationView readImageGroupConfirmation(String id, String groupId) {
        long actor = TradeMarketingImageFindingService.reviewer();
        var group = ownedImageGroup(id, groupId).receipt();
        var submitted = groupSubmissions.byGroup(actor, id, groupId);
        boolean current = drafts.read(id, null).revision() == group.revision();
        var saved = submitted == null ? null : groupSubmissions.confirmationBySubmission(actor, submitted.submissionId());
        ensureGroupReviewer(actor);
        if (saved == null) return new GroupConfirmationView(groupId, current, "NO_INTERNAL_CONFIRMATION", null, false);
        return new GroupConfirmationView(groupId, current, current ? saved.status() : "HISTORICAL_INTERNAL_CONFIRMATION",
                checkedGroupConfirmation(group, submitted, saved, () -> ensureGroupReviewer(actor)), false);
    }

    private static GroupConfirmationReceipt checkedGroupConfirmation(GroupReceipt group, GroupSubmissionReceipt submitted,
            GroupConfirmationReceipt confirmation, Runnable authorize) {
        checkedGroupSubmission(group, submitted, authorize);
        if (!submitted.submissionId().equals(confirmation.submissionId()) || !group.groupId().equals(confirmation.groupId())
                || !group.draftId().equals(confirmation.draftId()) || group.revision() != confirmation.revision()
                || !group.groupHash().equals(confirmation.groupHash())
                || !group.contentDigest().equals(confirmation.contentDigest())
                || !groupPreviewHashes(group).equals(confirmation.previewSha256())) throw conflict();
        return confirmation;
    }

    private GroupReviewTask validateCurrentReviewTarget(long actor, GroupReceipt group, GroupSubmissionReceipt submitted,
                                                        ListingMarketingCandidateCheckInput source) {
        return validateCurrentReviewTarget(actor, group, submitted, source, () -> ensureGroupReviewer(actor));
    }

    private GroupReviewTask validateCurrentReviewTarget(long actor, GroupReceipt group, GroupSubmissionReceipt submitted,
                                                        ListingMarketingCandidateCheckInput source, Runnable authorize) {
        authorize.run();
        if (!group.equals(ownedImageGroup(group.draftId(), group.groupId(), actor, authorize).receipt())
                || !submitted.equals(groupSubmissions.byGroup(actor, group.draftId(), group.groupId()))) throw conflict();
        validateCurrentGroupImages(group, source, actor, authorize);
        var current = groupSubmissions.findCurrentReviewTask(actor, group.draftId());
        if (current == null || !submitted.submissionId().equals(current.submissionId())
                || !group.groupHash().equals(current.groupHash())) throw conflict();
        authorize.run();
        return current;
    }

    private static List<String> groupPreviewHashes(GroupReceipt group) {
        return group.images().stream().map(GroupImage::previewSha256).toList();
    }

    private void validateCurrentGroupImages(GroupReceipt group, ListingMarketingCandidateCheckInput source,
                                            long actor, Runnable authorize) {
        for (var image : group.images().stream().sorted(java.util.Comparator.comparing(GroupImage::imageUuid)).toList()) {
            var candidate = read(group.draftId(), image.candidateId(), actor, authorize);
            if (!source.equals(previewCandidate(candidate, actor, authorize))) throw conflict();
            verifyImage(image.imageUuid(), image.imageVersion(), image.imageHash(), actor,
                    exactListingId(source.listingRef()), true);
        }
    }

    private static void ensureGroupReviewer(long actor) {
        // 明确本人专项权限，不将部门用权、同门店或管理员身份当作资格。
        if (TradeMarketingImageFindingService.reviewer() != actor) throw denied();
    }

    private static GroupSubmissionReceipt checkedGroupSubmission(GroupReceipt group, GroupSubmissionReceipt saved) {
        return checkedGroupSubmission(group, saved, () -> TradeMarketingDraftService.actor());
    }

    private static GroupSubmissionReceipt checkedGroupSubmission(GroupReceipt group, GroupSubmissionReceipt saved,
                                                                 Runnable authorize) {
        authorize.run();
        if (!group.groupId().equals(saved.groupId()) || !group.draftId().equals(saved.draftId())
                || group.revision() != saved.revision() || !group.groupHash().equals(saved.groupHash())
                || !group.contentDigest().equals(saved.contentDigest()) || !group.listingVersion().equals(saved.listingVersion())
                || !group.basisRef().equals(saved.basisRef())) throw conflict();
        return saved;
    }

    public GroupReceipt readImageGroup(String id, String groupId) {
        return ownedImageGroup(id, groupId).receipt();
    }

    public Preview readImageGroupPreview(String id, String groupId, int position) {
        if (position < 1 || position > 2) throw invalid();
        var entry = ownedImageGroup(id, groupId).entries().get(position - 1);
        return new Preview(entry.png(), entry.selection().previewSha256());
    }

    private TradeMarketingImageGroupLedger.Evidence ownedImageGroup(String id, String groupId) {
        long actor = TradeMarketingDraftService.actor();
        return ownedImageGroup(id, groupId, actor, () -> TradeMarketingDraftService.ensureActor(actor));
    }

    private TradeMarketingImageGroupLedger.Evidence ownedImageGroup(String id, String groupId, long actor, Runnable authorize) {
        authorize.run();
        if (!matches(id, "mtd-" + UUID_PATTERN) || !matches(groupId, "mtg-" + UUID_PATTERN)) throw invalid();
        var found = imageGroups.byId(actor, id, groupId);
        if (found == null) throw denied();
        authorize.run();
        return found;
    }

    private Prepared prepareGroupImage(String id, GroupRequest input, GroupImage selection, long actor) {
        var candidate = read(id, selection.candidateId(), actor, () -> TradeMarketingDraftService.ensureActor(actor));
        if (!matchesGroupImage(input, selection, candidate)) throw conflict();
        var rendered = renderCurrent(id, selection.candidateId(), actor);
        if (!candidate.equals(rendered.candidate()) || !selection.previewSha256().equals(rendered.preview().sha256())) {
            throw conflict();
        }
        return rendered;
    }

    private static boolean validGroupImage(GroupImage image) {
        return image != null && matches(image.candidateId(), "mti-" + UUID_PATTERN)
                && matches(image.imageUuid(), UUID_PATTERN) && image.imageVersion() > 0
                && matches(image.imageHash(), "[a-f0-9]{64}") && matches(image.previewSha256(), "[a-f0-9]{64}");
    }

    private static boolean matchesGroupImage(GroupRequest input, GroupImage selection, Receipt candidate) {
        return "COMPLETED_CASE".equals(candidate.marketingUse()) && input.revision() == candidate.revision()
                && input.contentDigest().equals(candidate.contentDigest()) && selection.imageUuid().equals(candidate.imageUuid())
                && selection.imageVersion() == candidate.imageVersion() && selection.imageHash().equals(candidate.imageHash());
    }

    private static GroupReceipt groupReplay(String id, GroupRequest input, long actor,
                                            TradeMarketingImageGroupLedger.Evidence previous) {
        TradeMarketingDraftService.ensureActor(actor);
        var receipt = previous.receipt();
        // 原请求只回历史回执；不将旧组标记为当前版本，也不重新授予任何权限。
        if (!id.equals(receipt.draftId()) || input.revision() != receipt.revision()
                || !input.contentDigest().equals(receipt.contentDigest()) || !input.images().equals(receipt.images())) throw conflict();
        return receipt;
    }

    public PacketReceipt submitPacket(String id, PacketRequest input) {
        long actor = TradeMarketingDraftService.actor();
        return submitPacket(id, input, actor, () -> TradeMarketingDraftService.ensureActor(actor), drafts::checkCandidate,
                null, null, null);
    }

    PacketReceipt submitWorkflowConversionPacket(String id, PacketRequest input, SelectedImage selected, String originalRun,
                TradeMarketingDraftService.SaleOrigin origin, com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        if (input == null || !TradeMarketingDraftService.validSaleOrigin(origin) || selected == null
                || !matches(input.requestId(), "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !matches(originalRun, "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || !matches(selected.imageUuid(), UUID_PATTERN) || selected.imageVersion() < 1
                || !matches(selected.imageHash(), "[a-f0-9]{64}")) throw invalid();
        long actor = Long.parseLong(lease.authorizationContext().actorId());
        String key = "supervised-image-review:" + token(input.requestId());
        byte[] hash = HexFormat.of().parseHex(token(String.join("\n", "supervised-trade-image-review:v1", originalRun,
                origin.contentId(), origin.revision().toString(), origin.contentHash(), id, input.candidateId(),
                input.revision().toString(), input.contentDigest(), input.previewSha256(), selected.imageUuid(),
                Long.toString(selected.imageVersion()), selected.imageHash())));
        return submitPacket(id, new PacketRequest(key, input.candidateId(), input.revision(), input.contentDigest(),
                input.previewSha256()), actor, () -> TradeMarketingDraftService.authorizeWorkflowWrite(lease),
                exact -> drafts.checkWorkflowTradeReview(exact, lease), origin, selected, hash);
    }

    private PacketReceipt submitPacket(String id, PacketRequest input, long actor, Runnable authorize,
            java.util.function.Function<ListingMarketingCandidateCheckInput, com.bkanent.common.listing.ListingMarketingCandidatePage.Item> check,
            TradeMarketingDraftService.SaleOrigin origin, SelectedImage selected, byte[] scopedHash) {
        authorize.run();
        if (!matches(id, "mtd-" + UUID_PATTERN) || input == null
                || !matches(input.requestId(), "[A-Za-z0-9._:-]{1,96}") || !matches(input.candidateId(), "mti-" + UUID_PATTERN)
                || input.revision() == null || input.revision() < 1 || !matches(input.contentDigest(), "[a-f0-9]{64}")
                || !matches(input.previewSha256(), "[a-f0-9]{64}")) throw invalid();
        if (origin != null) drafts.requireConversionOrigin(id, actor, origin);
        byte[] hash = scopedHash != null ? scopedHash : HexFormat.of().parseHex(AuthzCanonicalHash.bodyHash(String.join("\n",
                "trade-private-image-review-packet:v1", id, input.revision().toString(), input.contentDigest(), input.candidateId(),
                input.previewSha256()).getBytes(StandardCharsets.UTF_8)));
        var prior = packetByRequest(actor, input.requestId());
        if (prior != null) return packetReplay(prior, hash, authorize);

        try {
            var candidate = read(id, input.candidateId(), actor, authorize);
            if (candidate.revision() != input.revision() || !candidate.contentDigest().equals(input.contentDigest())) throw conflict();
            // 同一候选号不允许换图、换图版或引用别的稿；预览由既有带标渲染器重算。
            if (selected != null && !selected.equals(new SelectedImage(candidate.imageUuid(), candidate.imageVersion(),
                    candidate.imageHash()))) throw conflict();
            var prepared = renderCurrent(id, input.candidateId(), actor, authorize, check);
            if (!candidate.equals(prepared.candidate()) || !prepared.preview().sha256().equals(input.previewSha256())) throw conflict();

            return Objects.requireNonNull(tx.execute(status -> {
                lockOwnerHead(id, actor, authorize);
                var repeated = packetByRequest(actor, input.requestId());
                if (repeated != null) return packetReplay(repeated, hash, authorize);
                if (origin != null) drafts.requireConversionOrigin(id, actor, origin);
                validateLockedAfterHead(prepared, actor, authorize);
                if (TradeMarketingImageGroupSubmissionLedger.exists(jdbc, id, actor, candidate.revision())) throw conflict();
                String packetId = "mtp-" + UUID.randomUUID();
                long now = System.currentTimeMillis();
                int saved = jdbc.update("""
                        INSERT INTO marketing_trade_image_review_packet(packet_id,candidate_id,draft_id,revision,actor_user_id,
                            request_id,request_hash,preview_hash,preview_png,source_observed_ms,saved_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """, packetId, candidate.candidateId(), id, candidate.revision(), actor, input.requestId(), hash,
                        HexFormat.of().parseHex(prepared.preview().sha256()), prepared.preview().png(), prepared.observedMs(), now);
                if (saved != 1) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                authorize.run();
                return packetReceipt(packetId, candidate, prepared.preview().sha256(), prepared.observedMs(), now);
            }));
        } catch (AuthzException | RagException | DuplicateKeyException failure) {
            var committed = packetByRequest(actor, input.requestId());
            if (committed != null) return packetReplay(committed, hash, authorize);
            if (failure instanceof DuplicateKeyException) throw conflict();
            throw failure;
        }
    }

    public PacketReceipt readPacket(String id, String packetId) {
        long actor = TradeMarketingDraftService.actor();
        var stored = ownedPacket(id, packetId, actor);
        TradeMarketingDraftService.ensureActor(actor);
        return stored.receipt();
    }

    public ReplacementPage replacementOptions(String id, String packetId, int page, int pageSize) {
        long actor = TradeMarketingDraftService.actor();
        if (page < 1 || page > 500 || pageSize < 1 || pageSize > 50) throw invalid();
        try {
            var packet = readPacket(id, packetId);
            var candidate = read(id, packet.candidateId());
            var exact = previewCandidate(candidate);
            long listingId = exactListingId(exact.listingRef());
            // 先核本人当前房源和用途。交易依据过期时走原草稿续作，不从失效包暴露选图。
            drafts.checkCandidate(exact);
            boolean replace = !hasCurrentImage(candidate, actor, listingId);
            List<ReplacementImage> choices = replace ? jdbc.query("""
                    SELECT s.image_uuid,s.image_revision,s.image_hash
                    FROM marketing_draft_image_batch b
                    JOIN marketing_draft_image_success s ON s.batch_id=b.batch_id
                    JOIN marketing_draft_image_publication pub ON pub.image_uuid=s.image_uuid
                      AND pub.owner_user_id=b.owner_user_id AND pub.image_revision=s.image_revision AND pub.image_hash=s.image_hash
                    WHERE b.owner_user_id=? AND b.listing_id=? AND b.draft_content_id IS NULL
                      AND b.draft_revision_no IS NULL AND b.draft_content_hash IS NULL
                      AND s.image_revision=1 AND s.image_uuid<>?
                    ORDER BY pub.published_at DESC,s.image_uuid DESC LIMIT ? OFFSET ?
                    """, (r, n) -> new ReplacementImage(r.getString(1), r.getLong(2), r.getString(3), "AI 示意图"),
                    actor, listingId, packet.imageUuid(), pageSize + 1, (page - 1) * pageSize) : List.of();
            if (!candidate.equals(read(id, packet.candidateId())) || !packet.equals(readPacket(id, packetId))
                    || !exact.equals(previewCandidate(candidate))) throw conflict();
            TradeMarketingDraftService.ensureActor(actor);
            // 只返回候选引用和原另存入口；不替换现稿、不复用旧审批，也不产生素材对外用权。
            return new ReplacementPage(packetId, id, packet.revision(),
                    replace ? "RESELECT_IMAGE" : "CURRENT_IMAGE", page, pageSize, choices.size() > pageSize,
                    List.copyOf(choices.subList(0, Math.min(choices.size(), pageSize))),
                    replace ? exact : null, replace ? "/marketing/drafts/v2/trade" : null, false);
        } catch (DataAccessException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private boolean hasCurrentImage(Receipt candidate, long actor, long listingId) {
        try {
            verifyImage(candidate.imageUuid(), candidate.imageVersion(), candidate.imageHash(), actor, listingId, false);
            return true;
        } catch (AuthzException unavailable) {
            if (unavailable.code() == AuthzErrorCode.PERMISSION_DENIED || unavailable.code() == AuthzErrorCode.CONTEXT_CONFLICT) {
                return false;
            }
            throw unavailable;
        }
    }

    public Preview readPacketPng(String id, String packetId) {
        long actor = TradeMarketingDraftService.actor();
        return readPacketPng(id, packetId, actor, () -> TradeMarketingDraftService.ensureActor(actor));
    }

    Preview readPacketPng(String id, String packetId, long actor, Runnable authorize) {
        var stored = ownedPacket(id, packetId, actor);
        var png = jdbc.query("""
                SELECT preview_png FROM marketing_trade_image_review_packet
                WHERE packet_id=? AND actor_user_id=? AND draft_id=?
                """, (rs, n) -> rs.getBytes(1), packetId, actor, id).stream().findFirst().orElse(null);
        if (png == null || png.length < 45 || png.length > AiImageLabelService.MAX_PNG_BYTES
                || !stored.receipt().previewSha256().equals(previewHash(png))) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        authorize.run();
        return new Preview(png, stored.receipt().previewSha256());
    }

    PacketCheck checkPacketForInternalReview(String id, String packetId, String expectedHash, long actor) {
        return checkPacketForInternalReview(id, packetId, expectedHash, actor,
                () -> TradeMarketingDraftService.ensureActor(actor), drafts::checkCandidate, null, null);
    }

    void requireWorkflowReviewOrigin(String id, long actor, TradeMarketingDraftService.SaleOrigin origin) {
        drafts.requireConversionOrigin(id, actor, origin);
    }

    PacketCheck checkWorkflowPacket(String id, String packetId, String expectedHash, long revision, String digest,
                                    long actor, Runnable authorize, com.bkanent.common.a2a.A2aCredentialContext.Lease lease) {
        return checkPacketForInternalReview(id, packetId, expectedHash, actor, authorize,
                exact -> drafts.checkWorkflowTradeDecision(exact, lease), revision, digest);
    }

    private PacketCheck checkPacketForInternalReview(String id, String packetId, String expectedHash, long actor,
            Runnable authorize, java.util.function.Consumer<ListingMarketingCandidateCheckInput> check,
            Long revision, String digest) {
        authorize.run();
        var packet = ownedPacket(id, packetId, actor).receipt();
        if (!packet.previewSha256().equals(expectedHash) || revision != null
                && (packet.revision() != revision || !packet.contentDigest().equals(digest))) throw conflict();
        var candidate = read(id, packet.candidateId(), actor, authorize);
        var exact = previewCandidate(candidate, actor, authorize);
        long listingId = exactListingId(exact.listingRef());
        verifyImage(candidate.imageUuid(), candidate.imageVersion(), candidate.imageHash(), actor, listingId, false);
        // 冻结预览缺失、被替换或当前权威房源失效时，不能办理人工判断。
        readPacketPng(id, packetId, actor, authorize);
        check.accept(exact);
        return new PacketCheck(packet, candidate, exact, listingId);
    }

    void checkStillCurrentForInternalReview(PacketReceipt packet, long actor) {
        TradeMarketingDraftService.ensureActor(actor);
        var candidate = read(packet.draftId(), packet.candidateId());
        var exact = previewCandidate(candidate);
        if (!packet.equals(readPacket(packet.draftId(), packet.packetId()))) throw conflict();
        verifyImage(candidate.imageUuid(), candidate.imageVersion(), candidate.imageHash(), actor, exactListingId(exact.listingRef()), false);
        TradeMarketingDraftService.ensureActor(actor);
    }

    void lockCheckedPacket(PacketCheck check, long actor) {
        lockCheckedPacket(check, actor, () -> TradeMarketingDraftService.ensureActor(actor));
    }

    void lockCheckedPacket(PacketCheck check, long actor, Runnable authorize) {
        var packet = check.packet();
        lockOwnerHead(packet.draftId(), actor, authorize);
        var candidate = read(packet.draftId(), packet.candidateId(), actor, authorize);
        if (!packet.equals(ownedPacket(packet.draftId(), packet.packetId(), actor).receipt()) || !check.candidate().equals(candidate)
                || !check.exact().equals(previewCandidate(candidate, actor, authorize))) throw conflict();
        verifyImage(candidate.imageUuid(), candidate.imageVersion(), candidate.imageHash(), actor, check.listingId(), true);
        authorize.run();
    }

    private Prepared renderCurrent(String id, String candidateId, long actor) {
        return renderCurrent(id, candidateId, actor, () -> TradeMarketingDraftService.ensureActor(actor), drafts::checkCandidate);
    }

    private Prepared renderCurrent(String id, String candidateId, long actor, Runnable authorize,
            java.util.function.Function<ListingMarketingCandidateCheckInput, com.bkanent.common.listing.ListingMarketingCandidatePage.Item> check) {
        var candidate = read(id, candidateId, actor, authorize);
        var exact = previewCandidate(candidate, actor, authorize);
        long listingId = exactListingId(exact.listingRef());
        ensureOpen(id, candidate.revision(), actor);
        verifyImage(candidate.imageUuid(), candidate.imageVersion(), candidate.imageHash(), actor, listingId, false);
        check.apply(exact);

        // Only the immutable generated reference determines the source object; no network reads inside the write transaction.
        var source = new DraftImageSelectionService.ImageRef(UUID.fromString(candidate.imageUuid()),
                candidate.imageVersion(), candidate.imageHash());
        Preview preview;
        try {
            var rendered = artifacts.render(List.of(source)).get(0);
            preview = new Preview(rendered.bytes(), rendered.renderedHash());
        } catch (IOException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        var checked = check.apply(exact);
        try {
            return new Prepared(candidate, exact, listingId, preview, Instant.parse(checked.observedAt()).toEpochMilli());
        } catch (DateTimeParseException | ArithmeticException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private void validateLocked(Prepared prepared, long actor) {
        lockOwnerHead(prepared.candidate().draftId(), actor);
        validateLockedAfterHead(prepared, actor);
    }

    private void lockOwnerHead(String id, long actor) {
        lockOwnerHead(id, actor, () -> TradeMarketingDraftService.ensureActor(actor));
    }

    private void lockOwnerHead(String id, long actor, Runnable authorize) {
        authorize.run();
        var head = jdbc.query("""
                SELECT current_revision FROM marketing_trade_draft WHERE draft_id=? AND actor_user_id=? FOR UPDATE
                """, (rs, n) -> rs.getLong(1), id, actor);
        if (head.size() != 1) throw denied();
    }

    private void validateLockedAfterHead(Prepared prepared, long actor) {
        validateLockedAfterHead(prepared, actor, () -> TradeMarketingDraftService.ensureActor(actor));
    }

    private void validateLockedAfterHead(Prepared prepared, long actor, Runnable authorize) {
        var candidate = prepared.candidate();
        if (!candidate.equals(read(candidate.draftId(), candidate.candidateId(), actor, authorize))
                || !prepared.exact().equals(previewCandidate(candidate, actor, authorize))) throw conflict();
        ensureOpen(candidate.draftId(), candidate.revision(), actor);
        verifyImage(candidate.imageUuid(), candidate.imageVersion(), candidate.imageHash(), actor, prepared.listingId(), true);
        authorize.run();
    }

    private StoredPacket ownedPacket(String id, String packet, long actor) {
        if (!matches(id, "mtd-" + UUID_PATTERN) || !matches(packet, "mtp-" + UUID_PATTERN)) throw invalid();
        return jdbc.query(PACKET_SELECT + " AND p.draft_id=? AND p.packet_id=?", TradeMarketingImageCandidateService::packetRow,
                actor, id, packet).stream().findFirst().orElseThrow(TradeMarketingImageCandidateService::denied);
    }

    private StoredPacket packetByRequest(long actor, String requestId) {
        return jdbc.query(PACKET_SELECT + " AND p.request_id=?", TradeMarketingImageCandidateService::packetRow, actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private static StoredPacket packetRow(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new StoredPacket(new PacketReceipt(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                HexFormat.of().formatHex(rs.getBytes(5)), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9),
                rs.getString(10), rs.getString(11), HexFormat.of().formatHex(rs.getBytes(12)), Instant.ofEpochMilli(rs.getLong(13)),
                Instant.ofEpochMilli(rs.getLong(14)), "PENDING_DEIDENTIFICATION_REVIEW", false), rs.getBytes(15));
    }

    private static PacketReceipt packetReceipt(String id, Receipt source, String hash, long observedMs, long now) {
        return new PacketReceipt(id, source.candidateId(), source.draftId(), source.revision(), source.contentDigest(),
                source.imageUuid(), source.imageVersion(), source.imageHash(), source.marketingUse(), source.listingVersion(),
                source.basisRef(), hash, Instant.ofEpochMilli(observedMs), Instant.ofEpochMilli(now),
                "PENDING_DEIDENTIFICATION_REVIEW", false);
    }

    private static PacketReceipt packetReplay(StoredPacket prior, byte[] hash, Runnable authorize) {
        authorize.run();
        if (!MessageDigest.isEqual(prior.requestHash(), hash)) throw conflict();
        return prior.receipt();
    }

    private ListingMarketingCandidateCheckInput previewCandidate(Receipt receipt) {
        long actor = TradeMarketingDraftService.actor();
        return previewCandidate(receipt, actor, () -> TradeMarketingDraftService.ensureActor(actor));
    }

    private ListingMarketingCandidateCheckInput previewCandidate(Receipt receipt, long actor, Runnable authorize) {
        var exact = TradeMarketingDraftService.reviewCandidate(drafts.readOwn(receipt.draftId(), null, actor, authorize),
                new TradeMarketingDraftService.SubmitRequest(null, receipt.revision(), receipt.contentDigest()));
        if (!exact.marketingUse().equals(receipt.marketingUse()) || !exact.expectedListingVersion().equals(receipt.listingVersion())
                || !exact.expectedBasisRef().equals(receipt.basisRef())) throw conflict();
        return exact;
    }

    private void ensureOpen(String draft, long revision, long actor) {
        var found = jdbc.query("""
                SELECT review_id FROM marketing_trade_draft_review WHERE draft_id=? AND revision=? AND actor_user_id=?
                """, (rs, n) -> rs.getString(1), draft, revision, actor);
        if (!found.isEmpty()) throw conflict();
    }

    private static long exactListingId(com.bkanent.common.listing.ListingRef ref) {
        if (!"legacy-local".equals(ref.sourceSystem()) || !matches(ref.sourceId(), "[1-9][0-9]{0,18}")) throw conflict();
        try {
            return Long.parseLong(ref.sourceId());
        } catch (NumberFormatException invalidListing) {
            throw conflict();
        }
    }

    private void verifyImage(Nomination input, long actor, long listingId, boolean lock) {
        verifyImage(input.imageUuid(), input.imageVersion(), input.imageHash(), actor, listingId, lock);
    }

    private void verifyImage(String uuid, long version, String hash, long actor, long listingId, boolean lock) {
        String suffix = lock ? " FOR UPDATE" : "";
        var generation = jdbc.query("""
                SELECT s.image_revision,s.image_hash
                FROM marketing_draft_image_success s JOIN marketing_draft_image_batch b ON b.batch_id=s.batch_id
                WHERE s.image_uuid=? AND b.owner_user_id=? AND b.listing_id=?
                    AND b.draft_content_id IS NULL AND b.draft_revision_no IS NULL AND b.draft_content_hash IS NULL
                """ + suffix, (rs, n) -> new Edition(rs.getLong(1), rs.getString(2)), uuid, actor, listingId);
        if (generation.size() != 1) throw denied();
        var original = generation.get(0);
        if (original.version() != 1) throw denied();
        var publication = jdbc.query("""
                SELECT image_revision,image_hash FROM marketing_draft_image_publication
                WHERE image_uuid=? AND owner_user_id=?
                """ + suffix, (rs, n) -> new Edition(rs.getLong(1), rs.getString(2)), uuid, actor);
        if (publication.size() != 1) throw denied();
        if (!original.equals(publication.get(0)) || original.version() != version
                || !original.hash().equals(hash)) throw conflict();
    }

    private Stored byRequest(long actor, String requestId) {
        return jdbc.query(SELECT + " AND request_id=?", TradeMarketingImageCandidateService::row, actor, requestId)
                .stream().findFirst().orElse(null);
    }

    private static Stored row(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Stored(receipt(rs.getString(1), rs.getString(2), rs.getLong(3), HexFormat.of().formatHex(rs.getBytes(4)),
                rs.getString(5), rs.getLong(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10),
                rs.getLong(11)), rs.getBytes(12));
    }

    private static Receipt receipt(String candidateId, String id, long revision, String digest, String uuid, long version,
                                   String hash, String use, String listingVersion, String basis, long now) {
        return new Receipt(candidateId, id, revision, digest, uuid, version, hash, use, listingVersion, basis,
                Instant.ofEpochMilli(now), "AI 示意图", "PRIVATE_CANDIDATE", true, false);
    }

    private static Receipt replay(Stored previous, byte[] hash, long actor) {
        TradeMarketingDraftService.ensureActor(actor);
        if (!MessageDigest.isEqual(previous.requestHash(), hash)) throw conflict();
        return previous.receipt();
    }

    private static String previewHash(byte[] png) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png));
        } catch (NoSuchAlgorithmException missingAlgorithm) {
            throw new IllegalStateException(missingAlgorithm);
        }
    }

    private static boolean matches(String input, String pattern) { return input != null && input.matches(pattern); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record Nomination(String requestId, Long revision, String contentDigest, String marketingUse,
                             String imageUuid, Long imageVersion, String imageHash) { }

    public record Receipt(String candidateId, String draftId, long revision, String contentDigest, String imageUuid,
                          long imageVersion, String imageHash, String marketingUse, String listingVersion, String basisRef,
                          Instant savedAt, String label, String status, boolean needsDeidentificationReview,
                          boolean publishable) { }

    public record ReplacementImage(String imageUuid, long imageVersion, String imageHash, String label) { }
    public record ReplacementPage(String originalPacketId, String draftId, long expectedDraftRevision, String status,
                                  int page, int pageSize, boolean hasMore, List<ReplacementImage> items,
                                  @JsonInclude(JsonInclude.Include.NON_NULL) ListingMarketingCandidateCheckInput saveCandidate,
                                  @JsonInclude(JsonInclude.Include.NON_NULL) String saveDraftPath,
                                  boolean publishable) { }

    private static String token(String text) {
        return AuthzCanonicalHash.bodyHash(text.getBytes(StandardCharsets.UTF_8));
    }

    record SelectedImage(String imageUuid, long imageVersion, String imageHash) { }
    public record GroupImage(String candidateId, String imageUuid, long imageVersion, String imageHash,
                             String previewSha256) { }
    public record GroupRequest(String requestId, long revision, String contentDigest, List<GroupImage> images) {
        public GroupRequest {
            if (images != null) images = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(images));
        }
    }
    public record GroupSubmissionRequest(String requestId, long revision, String contentDigest, String groupHash,
                                         boolean confirmSubmit) { }
    public record GroupSubmissionReceipt(String submissionId, String groupId, String draftId, long revision,
                                         String groupHash, String contentDigest, String listingVersion, String basisRef,
                                         Instant submittedAt, String status, boolean publishable) { }
    public record GroupFindingRequest(String requestId, String submissionId, long revision, String contentDigest,
                                      String groupHash, List<String> previewSha256, boolean confirmReturn,
                                      TradeMarketingImageFindingService.FindingReason reason) {
        public GroupFindingRequest {
            if (previewSha256 != null) previewSha256 = java.util.Collections.unmodifiableList(
                    new java.util.ArrayList<>(previewSha256));
        }
    }
    public record GroupFindingReceipt(String findingId, String submissionId, String groupId, String draftId, long revision,
                                      String groupHash, String contentDigest, List<String> previewSha256,
                                      TradeMarketingImageFindingService.FindingReason reason, String remediation,
                                      Instant recordedAt, String status, boolean publishable) { }
    public record GroupFindingView(String groupId, boolean currentRevision, String state,
            @JsonInclude(JsonInclude.Include.NON_NULL) GroupFindingReceipt receipt, boolean publishable) { }
    public record GroupConfirmationRequest(String requestId, String submissionId, long revision, String contentDigest,
                                           String groupHash, List<String> previewSha256, boolean humanReviewedDeidentification,
                                           com.bkanent.marketing.campaign.MarketingHrInternalCaseMq.GroupRoute internalMq) {
        public GroupConfirmationRequest(String k,String s,long r,String c,String g,List<String> p,boolean ok){this(k,s,r,c,g,p,ok,null);}
        public GroupConfirmationRequest {
            if (previewSha256 != null) previewSha256 = java.util.Collections.unmodifiableList(
                    new java.util.ArrayList<>(previewSha256));
        }
    }
    public record GroupConfirmationReceipt(String confirmationId, String submissionId, String groupId, String draftId,
                                           long revision, String groupHash, String contentDigest, List<String> previewSha256,
                                           Instant confirmedAt, String status, boolean publishable,
                                           @JsonInclude(JsonInclude.Include.NON_NULL) String internalReviewRef) {
        public GroupConfirmationReceipt(String i,String s,String g,String d,long r,String h,String c,List<String> p,Instant at,String state,boolean pub){
            this(i,s,g,d,r,h,c,p,at,state,pub,null);
        }
        GroupConfirmationReceipt withInternalReview(String ref){
            return new GroupConfirmationReceipt(confirmationId,submissionId,groupId,draftId,revision,groupHash,contentDigest,previewSha256,
                confirmedAt,status,publishable,ref);
        }
    }
    public record GroupConfirmationView(String groupId, boolean currentRevision, String state,
            @JsonInclude(JsonInclude.Include.NON_NULL) GroupConfirmationReceipt receipt, boolean publishable) { }
    public record GroupReviewTask(String submissionId, String groupId, String draftId, long revision,
                                  String groupHash, Instant submittedAt, String state, boolean publishable) { }
    public record GroupReviewReadiness(GroupReviewTask task, String contentDigest, List<String> previewSha256,
                                       String sourceObservedAt, String state, boolean publishable) { }
    public record GroupSubmissionView(String groupId, boolean currentRevision, String state,
            @JsonInclude(JsonInclude.Include.NON_NULL) GroupSubmissionReceipt receipt, boolean publishable) { }
    public record GroupReceipt(String groupId, String draftId, long revision, String contentDigest,
                               String listingVersion, String basisRef, String groupHash, Instant savedAt,
                               List<GroupImage> images, String status, boolean publishable) { }
    public record Preview(byte[] png, String sha256) { }
    public record PacketRequest(String requestId, String candidateId, Long revision, String contentDigest, String previewSha256) { }
    public record PacketReceipt(String packetId, String candidateId, String draftId, long revision, String contentDigest,
                                String imageUuid, long imageVersion, String imageHash, String marketingUse, String listingVersion,
                                String basisRef, String previewSha256, Instant sourceObservedAt, Instant submittedAt,
                                String status, boolean publishable) { }
    record PacketCheck(PacketReceipt packet, Receipt candidate, ListingMarketingCandidateCheckInput exact, long listingId) { }
    private record Prepared(Receipt candidate, ListingMarketingCandidateCheckInput exact, long listingId, Preview preview,
                            long observedMs) { }
    private record StoredPacket(PacketReceipt receipt, byte[] requestHash) { }

    private record Edition(long version, String hash) { }
    private record Stored(Receipt receipt, byte[] requestHash) { }
}
