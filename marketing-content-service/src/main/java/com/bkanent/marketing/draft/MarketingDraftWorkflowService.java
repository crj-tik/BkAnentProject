package com.bkanent.marketing.draft;

import com.bkanent.common.a2a.A2aInputException;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.marketing.campaign.CampaignDomainException;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.Channel;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.PreReviewUse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.bkanent.marketing.draft.MarketingDraftJdbcStore.Stage;
import static com.bkanent.marketing.draft.DraftImageCandidateLedger.DraftRef;
import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.AGENT;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SAVE;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SUBMIT_WITH_IMAGES;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.SUBMIT_WITH_LICENSED_IMAGES;
import static com.bkanent.marketing.draft.MarketingDraftWorkflowHandler.VERSION;

@Service
public class MarketingDraftWorkflowService {
    private static final String REVIEW_DRAFT = "marketing.review-draft";
    private static final String RESOLVE_PRICE = "marketing.resolve-draft-price";
    private static final String CREATE_PURPOSE = "MARKETING_DRAFT_CREATE";
    private static final String CONFIRM_PURPOSE = "MARKETING_DRAFT_CONFIRM";
    private static final Pattern CONTENT_ID = Pattern.compile("mwd-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Duration REVIEW_TTL = Duration.ofMinutes(30);
    private static final String EMPTY_ASSET_HASH = sha256("[]");

    private final MarketingDraftJdbcStore store;
    private final DraftImageSelectionService images;
    private final ReviewedImageArtifacts artifacts;
    private final DepartmentPublicationAuthority publicationRights;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();
    @org.springframework.beans.factory.annotation.Value("${marketing.publication.application-contract-2.enabled:false}")
    private boolean publicationContract2;
    private MarketingHrWorkflowSaveOrigin hrStoreSave;
    @Autowired(required=false)
    void bindHrStoreSave(MarketingHrWorkflowSaveOrigin origin){this.hrStoreSave=origin;}
    @org.springframework.beans.factory.annotation.Value("${handoff.hr-rehearsal.store-continuation-enabled:false}")
    private boolean hrStoreContinuation;
    private MarketingHrWorkflowReviewOrigin hrStoreReview;
    @Autowired(required=false)
    void bindHrStoreReview(MarketingHrWorkflowReviewOrigin origin){this.hrStoreReview=origin;}
    private MarketingPublicationBodyOrigin publicationBodyOrigin;
    @Autowired(required=false)
    void bindPublicationBodyOrigin(MarketingPublicationBodyOrigin origin){this.publicationBodyOrigin=origin;}
    private com.bkanent.marketing.campaign.PublicationApplicationV2 publicationApplication;
    @Autowired(required=false)
    void bindPublicationApplication(com.bkanent.marketing.campaign.PublicationApplicationV2 application) {
        this.publicationApplication=application;
    }

    @Autowired
    MarketingDraftWorkflowService(MarketingDraftJdbcStore store, DraftImageSelectionService images, ObjectMapper mapper,
                                  ReviewedImageArtifacts artifacts, DepartmentPublicationAuthority publicationRights) {
        this(store, images, mapper, Clock.systemUTC(), artifacts, publicationRights);
    }

    MarketingDraftWorkflowService(MarketingDraftJdbcStore store, DraftImageSelectionService images, ObjectMapper mapper, Clock clock) {
        this(store, images, mapper, clock, null);
    }

    MarketingDraftWorkflowService(MarketingDraftJdbcStore store, DraftImageSelectionService images, ObjectMapper mapper,
                                  Clock clock, ReviewedImageArtifacts artifacts) {
        this(store, images, mapper, clock, artifacts, null);
    }

    MarketingDraftWorkflowService(MarketingDraftJdbcStore store, DraftImageSelectionService images, ObjectMapper mapper,
                                  Clock clock, ReviewedImageArtifacts artifacts, DepartmentPublicationAuthority publicationRights) {
        this.store = store;
        this.images = images;
        this.artifacts = artifacts;
        this.mapper = mapper;
        this.clock = clock;
        this.publicationRights = publicationRights;
    }

    @Transactional
    public JsonNode apply(JsonNode request, Actor actor, Runnable reauthorize) {
        String action = request.path("action").textValue();
        String messageId = request.path("messageId").textValue();
        String workflowId = request.path("workflowId").textValue();
        boolean initial = "REQUEST".equals(request.path("kind").textValue());
        var continuation=com.bkanent.common.authz.HrHandoffStoreContinuation.parse(workflowId);
        if(continuation!=null){
            if(!hrStoreContinuation||!actor.run().equals(workflowId)||(!SAVE.equals(action)&&!MarketingDraftWorkflowHandler.SUBMIT.equals(action)))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if(initial){
                var p=request.path("payload");
                if(SAVE.equals(action)&&(p.has("expectedDraft")||p.has("clearImages")
                        ||!"legacy-local".equals(p.at("/listingRef/sourceSystem").textValue())
                        ||!Long.toString(continuation.listing()).equals(p.at("/listingRef/sourceId").textValue())))
                    throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                if(!SAVE.equals(action)&&(!p.path("selectedAssets").isArray()||!p.path("selectedAssets").isEmpty()
                        ||!store.originatedInRun(p.at("/draft/contentId").asText(),actor.owner(),actor.run(),actor.session())))
                    throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
        }
        String taskId = initial ? messageId : request.path("payload").path("agentTaskId").textValue();
        if (taskId == null || messageId == null || workflowId == null) throw invalidCheckpoint();
        String version=WorkflowContractRegistry.supervisedVersion(AGENT,action,request);
        if (!version.equals(request.path("contractVersion").textValue())) throw invalidCheckpoint();
        boolean application=MarketingDraftWorkflowHandler.APPLY_PUBLICATION.equals(action);
        if (!VERSION.equals(version)) {
            if (!publicationContract2 || publicationApplication==null)
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            publicationApplication.requireContract2Migration();
        }
        // The original, signed REQUEST envelope ID is stable across retries with fresh SDK task IDs.
        String scope = initial ? sha256(mapper.valueToTree(List.of(actor.owner(), actor.run(), actor.session(), workflowId,
                action, request.path("idempotencyKey").asText())).toString()) : null;
        if (initial) {
            contracts.validateRequest(AGENT, action, version, request);
            if (application && publicationContract2 && VERSION.equals(version)) {
                // 切换后 1.0 只许读原回执/依原检查点续接；禁止用旧形状开启新受理。
                var existing = store.lockTask(taskId);
                if (existing == null || existing.stage()==Stage.INITIAL)
                    throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            } else {
                store.reserve(taskId, scope, actor.owner(), actor.run(), actor.session(), request);
            }
        }
        var task = store.lockTask(taskId);
        if (task == null || task.owner() != actor.owner() || !task.run().equals(actor.run()) || !task.session().equals(actor.session())
                || !task.workflow().equals(workflowId) || !task.action().equals(action)
                || !version.equals(task.initial().path("contractVersion").textValue())
                || initial && !task.scope().equals(scope)) {
            throw invalidCheckpoint();
        }
        reauthorize.run();
        String hash = MarketingReturnLineage.requestHash(request);
        var receipt = store.receipt(task, messageId);
        if (receipt != null) {
            if (!receipt.hash().equals(hash)) throw invalidCheckpoint();
            return receipt.result();
        }
        if (!initial) {
            if (task.stage() == Stage.INITIAL || task.stage() == Stage.DONE) throw invalidCheckpoint();
            contracts.validateResume(AGENT, action, version, task.checkpoint(), request);
        } else if (task.stage() != Stage.INITIAL) {
            throw invalidCheckpoint();
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        ObjectNode result = result(request, now);
        Transition next;
        try {
            next = switch (task.stage()) {
                case INITIAL -> start(task, result, actor);
                case SAVE_SOURCE -> sourceForSave(task, request, result, now);
                case REVIEW, PRICE -> decide(task, request, result, now, actor);
                case REVIEW_SOURCE, PRICE_SOURCE -> task.stage()==Stage.REVIEW_SOURCE
                        && MarketingDraftWorkflowHandler.APPLY_PUBLICATION.equals(task.action())
                        ? sourceForApplication(task,request,result,now,actor,reauthorize)
                        : sourceForReview(task,request,result,now,actor);
                case DONE -> throw invalidCheckpoint();
            };
        } catch (DuplicateKeyException duplicate) {
            // Do not let a different signed message reuse a decision/approval/dependency consumed elsewhere.
            if (task.stage() == Stage.INITIAL) throw duplicate;
            throw invalidCheckpoint();
        }
        contracts.validateResponse(AGENT, action, version, request, result);
        store.checkpoint(task, next.stage(), next.state(), result);
        store.receipt(task, messageId, hash, result);
        if (initial && (MarketingReturnLineage.ACTION.equals(action) || SUBMIT_WITH_IMAGES.equals(action))
                && next.stage() == Stage.REVIEW
                && actor.hasOriginalOrganization() && actor.run().equals(workflowId)) {
            // 冻结实际进入待审的签入组织与回执；历史同键恢复在此前返回，不能补写来源。
            var original = mapper.createObjectNode().put("company", actor.company()).put("department", actor.department())
                    .put("waitMessage", result.path("messageId").textValue())
                    .put("challenge", result.at("/payload/challengeId").textValue())
                    .put("expiresAt", result.at("/payload/expiresAt").textValue());
            original.set("draft", next.state().path("draft"));
            if (SUBMIT_WITH_IMAGES.equals(action)) {
                // 正式送审冻结的是渲染派生稿；原请求只证明选择依据，不能充当实际新稿版。
                original.set("selectionDraft", request.at("/payload/draft"));
                original.set("selectedAssets", request.at("/payload/selectedAssets"));
                original.put("renderedManifest", result.at("/payload/view/draft/assetHash").textValue());
            }
            audit(task, request, "AUTHENTICATED_REVIEW_OPENED", null, null, null, original, now);
        }
        boolean keptPrice = task.stage() == Stage.PRICE_SOURCE
                && "KEEP_DRAFT_PRICE".equals(task.state().at("/priceDecision/decision").textValue());
        if ((task.stage() == Stage.REVIEW_SOURCE || keptPrice) && MarketingReturnLineage.ACTION.equals(action)
                && "APPROVE".equals(task.state().at("/reviewDecision/decision").textValue())
                && "SUCCEEDED".equals(result.path("status").textValue()) && actor.hasOriginalOrganization()
                && actor.run().equals(workflowId)) {
            // 只在实际通过时写确切完成点；继续等调价选择或生成新版都不是通过。
            var finalScope = mapper.createObjectNode().put("company", actor.company()).put("department", actor.department())
                    .put("decisionId", task.state().at("/reviewDecision/decisionId").textValue())
                    .put("approvalId", result.at("/payload/approvalId").textValue())
                    .put("waitMessage", request.path("inReplyTo").textValue())
                    .put("dependency", request.at("/payload/dependencyId").textValue())
                    .put("observation", request.at("/payload/outcome/messageId").textValue());
            if (keptPrice) finalScope.put("priceDecisionId", task.state().at("/priceDecision/decisionId").textValue());
            audit(task, request, "APPROVAL_FINALIZED", null, null, null, finalScope, now);
        }
        // 该证据与原受管任务、回执和稿版同事务写入。历史重放在此之前返回，不补记组织。
        if (SAVE.equals(action) && actor.hasOriginalOrganization() && actor.run().equals(workflowId)) {
            if (initial) store.recordSaveLineage(task, actor, request);
            else if ("SUCCEEDED".equals(result.path("status").textValue())) {
                store.linkSaveReceipt(task, actor, messageId, result);
            }
        }
        if(hrStoreSave!=null)hrStoreSave.record(task,request,result,next.stage(),initial);
        if(hrStoreReview!=null)hrStoreReview.record(task,request,result,next.stage(),initial,now);
        reauthorize.run(); // expired proofs cannot commit a transition that acquired locks slowly
        return result;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public JsonNode applyImageRefresh(JsonNode request, Actor actor, Runnable reauthorize) {
        boolean replace = MarketingDraftWorkflowHandler.REPLACE_IMAGES.equals(request.path("action").asText());
        String action = replace ? MarketingDraftWorkflowHandler.REPLACE_IMAGES : MarketingDraftWorkflowHandler.REFRESH_IMAGES;
        contracts.validateRequest(AGENT, action, VERSION, request);
        if (!actor.run().equals(request.path("workflowId").textValue())) throw invalidCheckpoint();
        reauthorize.run();
        var requested = request.at("/payload/draft");
        if (!requested.path("revision").canConvertToLong()) throw invalidCheckpoint();
        var expected = new DraftRef(requested.path("contentId").textValue(), requested.path("revision").longValue(),
                requested.path("contentHash").textValue());
        List<ImageRef> replacement = replace ? imageRefs(request.at("/payload/replacementAssets")) : null;
        var result = result(request, clock.instant());
        try {
            if (!store.originatedInRun(expected.contentId(), actor.owner(), actor.run(), actor.session())) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            var refreshed = refreshImages(expected, actor.owner(), reauthorize, replacement,
                    request.at("/payload/reopenForReview").asBoolean());
            var draft = store.lockDraft(refreshed.draft().contentId(), actor.owner());
            if (draft == null || draft.version() != refreshed.draft().revision() || !draft.hash().equals(refreshed.draft().contentHash())) {
                throw new IllegalStateException("Image refresh checkpoint inconsistent");
            }
            result.put("status", "SUCCEEDED").set("payload", draft.view());
        } catch (AuthzException unavailable) {
            if (unavailable.code() != AuthzErrorCode.CONTEXT_CONFLICT && unavailable.code() != AuthzErrorCode.PERMISSION_DENIED) throw unavailable;
            fail(result, unavailable.code() == AuthzErrorCode.CONTEXT_CONFLICT ? "DRAFT_IMAGE_REFRESH_CONFLICT" : "DRAFT_IMAGE_REFRESH_ACCESS_DENIED",
                    replace ? "The requested replacement images cannot be used" : "The current image revision cannot be adopted", "NONE");
        }
        reauthorize.run();
        contracts.validateResponse(AGENT, action, VERSION, request, result);
        return result;
    }

    /** Append a working successor only when at least one selected UUID has a newly published version (LR-227). */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RefreshResult refreshImages(DraftRef expected) {
        Runnable reauthorize = () -> AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.WRITE);
        reauthorize.run();
        var result = refreshImages(expected, VerifiedDomainAuthorization.requireActorId(), reauthorize, null, false);
        reauthorize.run();
        return result;
    }

    /** Read the exact current draft without adopting a new image or creating review work. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SelectionUpdate selectionUpdate(DraftRef expected) {
        AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.WRITE);
        long owner = VerifiedDomainAuthorization.requireActorId();
        requireDraftReference(expected);
        var draft = store.lockDraft(expected.contentId(), owner);
        if (draft == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        if (draft.version() != expected.revision() || !draft.hash().equals(expected.contentHash())) throw refreshConflict();
        SelectionUpdate result;
        try {
            var selected = images.lockStoredSelections(draft.id(), draft.version(), owner);
            var attached = imageRefs(draft.view().path("assetRefs"));
            requireMatchingSelections(attached, selected);
            var previous = attached.isEmpty() ? selected : attached;
            if (previous.isEmpty()) {
                result = new SelectionUpdate(SelectionUpdateState.NO_SELECTION, List.of());
            } else {
                var current = images.lockLatestVisible(previous, owner);
                result = current.equals(previous) ? new SelectionUpdate(SelectionUpdateState.CURRENT, List.of())
                        : new SelectionUpdate(SelectionUpdateState.UPDATE_AVAILABLE, current);
            }
        } catch (AuthzException unavailable) {
            if (unavailable.code() != AuthzErrorCode.PERMISSION_DENIED
                    && unavailable.code() != AuthzErrorCode.CONTEXT_CONFLICT) throw unavailable;
            // A single unavailable image makes the proposed change unusable. Do not disclose partial results.
            result = new SelectionUpdate(SelectionUpdateState.UNAVAILABLE, List.of());
        }
        AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.WRITE);
        // 只在普通待审且整组候选确切可读时给前端操作提示。已进入决定复查或专项用权稿不推断。
        if (result.state() == SelectionUpdateState.UPDATE_AVAILABLE
                && store.isOrdinaryPendingImageReview(draft, owner, clock.instant())) {
            return new SelectionUpdate(result.state(), result.currentAssets(), true);
        }
        return result;
    }

    private static void requireDraftReference(DraftRef expected) {
        if (expected == null || expected.contentId() == null || !CONTENT_ID.matcher(expected.contentId()).matches()
                || expected.revision() < 1 || expected.contentHash() == null || !expected.contentHash().matches("[a-f0-9]{64}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
    }

    private static void requireMatchingSelections(List<ImageRef> attached, List<ImageRef> selected) {
        if (!attached.isEmpty() && !selected.isEmpty()
                && (attached.size() != selected.size() || !selected.containsAll(attached))) throw refreshConflict();
    }

    private RefreshResult refreshImages(DraftRef expected, long owner, Runnable reauthorize,
                                        List<ImageRef> replacement, boolean reopen) {
        requireDraftReference(expected);
        var draft = store.lockDraft(expected.contentId(), owner);
        if (draft == null) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        boolean replace = replacement != null;
        boolean exact = draft.version() == expected.revision() && draft.hash().equals(expected.contentHash());
        var source = draft.refreshSource();
        if (!exact && (source == null || source.path("revision").longValue() != expected.revision()
                || source.path("replacement").asBoolean() != replace
                || source.path("reopenForReview").asBoolean() != reopen
                || !expected.contentHash().equals(source.path("contentHash").textValue()))) throw refreshConflict();

        var selected = images.lockStoredSelections(draft.id(), draft.version(), owner);
        var attached = imageRefs(draft.view().path("assetRefs"));
        if (!exact || !replace) requireMatchingSelections(attached, selected);
        var previous = attached.isEmpty() ? selected : attached;
        List<ImageRef> current;
        if (replace) {
            if (previous.isEmpty() || (!exact && !replacement.equals(attached))
                    || replacement.isEmpty() || replacement.size() > 9
                    || replacement.stream().map(ImageRef::imageUuid).distinct().count() != replacement.size()) {
                throw refreshConflict();
            }
            if (!images.lockCurrentPublications(replacement, owner)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            current = replacement;
        } else if (reopen) {
            if (attached.isEmpty() || (exact && !store.approved(draft))) throw refreshConflict();
            if (!images.lockCurrentPublications(attached, owner)) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            current = attached;
        } else {
            current = previous.isEmpty() ? List.of() : images.lockLatestVisible(previous, owner);
        }
        reauthorize.run();
        var head = new DraftRef(draft.id(), draft.version(), draft.hash());
        if (!exact) {
            // A replay is not a new refresh and must not disclose an obsolete or now inaccessible selection.
            if (!previous.equals(current) || selected.isEmpty()) throw refreshConflict();
            return new RefreshResult(head, current);
        }
        if (!reopen && (replace ? attached : previous).equals(current)) return new RefreshResult(head, current);

        // KI-333: append a working revision even after delivery. The original review and attempts stay frozen;
        // a fresh review and the publication workflow's per-target checks are independent of this refresh.
        ObjectNode working = draft.view().deepCopy();
        working.remove("ref");
        ArrayNode assets = working.putArray("assetRefs");
        current.forEach(image -> addImageRef(assets, image));
        // Working exact selections are not a rendered review manifest. Only submit-with-images creates that manifest.
        working.put("assetHash", sha256(canonical(assets).toString()));
        long next = Math.incrementExact(draft.version());
        DraftRef successor = reference(draft.id(), next, working);
        store.refreshedRevision(draft.id(), next, successor.contentHash(), working, draft, replace, reopen, clock.instant());
        images.saveRefreshSelections(successor, owner, current);
        reauthorize.run();
        return new RefreshResult(successor, current);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public byte[] reviewImage(String contentId, long revision, String draftHash, UUID imageUuid) {
        var review = inspectImageReview(contentId, revision, draftHash);
        if (review == null || review.state() != ReviewImageState.CURRENT) return null;
        var selected = review.images().stream().filter(ref -> ref.imageUuid().equals(imageUuid)).findFirst().orElse(null);
        if (selected == null) return null;
        byte[] png = artifacts.read(contentId, revision, selected);
        return liveImageReview(review) ? png : null;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReviewImageState reviewImageState(String contentId, long revision, String draftHash) {
        var review = inspectImageReview(contentId, revision, draftHash);
        return review != null && liveImageReview(review) ? review.state() : null;
    }

    private OpenImageReview inspectImageReview(String contentId, long revision, String draftHash) {
        AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.REVIEW);
        if (contentId == null || !CONTENT_ID.matcher(contentId).matches() || revision < 1 || draftHash == null) return null;
        long owner = AuthzRequestScope.actorId();
        // Licensed reviews must take the account lock before the draft/image locks.
        var licensed = store.activeLicensedReview(contentId, revision, owner);
        var target = licensed == null ? null : lockLicensedTarget(licensed.initial().path("payload"), MarketingDraftWorkflowHandler.REVIEW);
        if (licensed != null && target == null) return null;
        var draft = store.lockDraft(contentId, owner);
        if (draft == null || draft.version() != revision || !draft.hash().equals(draftHash) || draft.activeReviewTask() == null
                || draft.reviewExpiresAt() == null || !draft.reviewExpiresAt().isAfter(clock.instant())
                || artifacts == null || !artifacts.matchesManifest(contentId, revision, draft.view())) return null;
        var refs = imageRefs(draft.view().path("assetRefs"));
        if (refs.isEmpty()) return null;
        ReviewImageState state;
        if (licensed == null) {
            if (store.activeLicensedReview(contentId, revision, owner) != null) return null;
            try {
                var current = images.lockLatestReviewVisible(refs, owner);
                state = current.equals(refs) ? ReviewImageState.CURRENT : ReviewImageState.UPDATE_AVAILABLE;
            } catch (AuthzException unavailable) {
                if (unavailable.code() != AuthzErrorCode.PERMISSION_DENIED
                        && unavailable.code() != AuthzErrorCode.CONTEXT_CONFLICT) throw unavailable;
                state = ReviewImageState.UNAVAILABLE;
            }
        } else {
            if (!licensed.taskId().equals(draft.activeReviewTask())) return null;
            state = licensedBindings(target, licensed.initial().path("payload"), owner, refs, licensed.state()) == null
                    ? ReviewImageState.UNAVAILABLE : ReviewImageState.CURRENT;
        }
        return new OpenImageReview(refs, draft.reviewExpiresAt(), state);
    }

    private boolean liveImageReview(OpenImageReview review) {
        AuthzRequestScope.requireOperation(MarketingDraftWorkflowHandler.REVIEW);
        return review.expiresAt().isAfter(clock.instant());
    }

    public enum ReviewImageState { CURRENT, UPDATE_AVAILABLE, UNAVAILABLE }
    private record OpenImageReview(List<ImageRef> images, Instant expiresAt, ReviewImageState state) { }

    private Transition start(MarketingDraftJdbcStore.Task task, ObjectNode result, Actor actor) {
        JsonNode input = task.initial().path("payload");
        if (MarketingDraftWorkflowHandler.APPLY_PUBLICATION.equals(task.action())) {
            if (publicationApplication==null || actor.company()==null || actor.company()<=0)
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if (!task.initial().path("idempotencyKey").equals(input.path("requestId"))) throw invalidCheckpoint();
            var approved=exactDraft(applicationDraft(task),task.owner());
            if (approved==null||store.confirmedForApplication(approved,task)==null) return draftUnavailable(result);
            // 复用已受管的房源复核阶段；实际分支仍由签名动作决定，不重开旧审核。
            return waitForSource(result,Stage.REVIEW_SOURCE,approved.view().at("/listingSnapshot/listingRef"),
                    CONFIRM_PURPOSE,mapper.createObjectNode());
        }
        if (SAVE.equals(task.action())) {
            if (input.has("expectedDraft")) {
                var previous = exactDraft(input.path("expectedDraft"), task.owner());
                if (previous == null) return draftUnavailable(result);
                if (hasImages(previous) && !canRestartImageDraft(task, previous, input)) return imagesRequireResubmit(result);
            }
            return waitForSource(result, Stage.SAVE_SOURCE, input.path("listingRef"), CREATE_PURPOSE, mapper.createObjectNode());
        }
        boolean licensed = SUBMIT_WITH_LICENSED_IMAGES.equals(task.action());
        var target = licensed ? lockLicensedTarget(input, MarketingDraftWorkflowHandler.WRITE) : null;
        if (licensed && target == null) return imageUseNotVerified(result);
        var draft = exactDraft(input.path("draft"), task.owner());
        if (draft == null || (!licensed && store.approved(draft))) return draftUnavailable(result);
        // Waiting on the draft lock must not shorten a new review or preserve an expired one.
        Instant openedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (draft.reviewExpiresAt() != null && draft.reviewExpiresAt().isAfter(openedAt)) return draftUnavailable(result);
        if (!SUBMIT_WITH_IMAGES.equals(task.action()) && !licensed) {
            return hasImages(draft) ? imagesRequireResubmit(result) : reviewWait(task, result, draft.view(), openedAt);
        }
        var requested = imageRefs(input.path("selectedAssets"));
        List<LicensedBinding> bindings = List.of();
        if (licensed) {
            bindings = licensedBindings(target, input, task.owner(), requested, null);
            if (bindings == null || bindings.isEmpty()) return imageUseNotVerified(result);
        } else if (images.lockExactSelection(draft.id(), draft.version(), task.owner(), requested).isEmpty()) {
            return imageSelectionChanged(result);
        }
        if (AiImageClaims.misrepresents(draft.view())) {
            return imageCopyMisrepresented(result);
        }
        List<ReviewedImageArtifacts.Artifact> rendered;
        try {
            if (artifacts == null) throw new java.io.IOException("Image preparation not configured");
            rendered = artifacts.render(requested);
        } catch (java.io.IOException unavailable) {
            return fail(result, "DRAFT_IMAGE_PREVIEW_UNAVAILABLE", "A labeled review image could not be prepared", "NONE");
        }
        openedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var revision = newImageRevision(draft, rendered, openedAt);
        if (licensed) {
            images.copyContinuationSelections(new DraftRef(draft.id(), draft.version(), draft.hash()),
                    revision.at("/ref/revision").longValue(), task.owner(), requested);
        }
        var next = reviewWait(task, result, revision, openedAt);
        if (licensed) {
            ((ObjectNode) result.at("/payload/view")).set("publicationTarget", input.path("publicationTarget").deepCopy());
            var rights = ((ObjectNode) next.state()).putObject("licensedRights");
            bindings.forEach(binding -> rights.put(binding.use().imageUuid(), binding.rightId()));
        }
        return next;
    }

    private Transition imageCopyMisrepresented(ObjectNode result) {
        return fail(result, "DRAFT_IMAGE_COPY_MISREPRESENTED", "AI imagery cannot describe itself as actual property evidence", "NONE");
    }

    private JsonNode applicationDraft(MarketingDraftJdbcStore.Task task) {
        String version=task.initial().path("contractVersion").textValue();
        return task.initial().path("payload").path(VERSION.equals(version)?"draft":"reviewedDraft");
    }

    private Transition sourceForApplication(MarketingDraftJdbcStore.Task task, JsonNode request, ObjectNode result,
                                             Instant now, Actor actor, Runnable reauthorize) {
        if (publicationApplication==null || actor.company()==null || actor.company()<=0)
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var input=task.initial().path("payload");
        var approved=exactDraft(applicationDraft(task),task.owner());
        var confirmed=approved==null?null:store.confirmedForApplication(approved,task);
        if (confirmed==null) return draftUnavailable(result);
        var listingRef=approved.view().at("/listingSnapshot/listingRef");
        var source=listingObservation(task,request,listingRef,CONFIRM_PURPOSE,now);
        reauthorize.run();
        // 审批只认原稿原版的业务资料；新观察不能用相近挂牌、版本或摘要替换。
        String version=task.initial().path("contractVersion").textValue();
        var payload=publicationApplication.apply(actor.company(),task.owner(),input.path("requestId").textValue(),version,
                input.path("channel").textValue(),input.path("targetRef").textValue(),approved.view(),
                source==null?mapper.createObjectNode():source,source!=null&&sameSource(confirmed,source),()->{
                    var copy=approved.view().deepCopy();
                    ((ObjectNode)copy).remove("ref");
                    long revision=Math.incrementExact(approved.version());
                    var working=persistRevision(approved.id(),revision,(ObjectNode)copy,approved.listingSnapshot(),now);
                    // 拷贝的是旧清单引用，绝不授予其中任何图的浏览或使用许可。
                    images.saveRefreshSelections(new DraftRef(approved.id(),revision,working.at("/ref/contentHash").textValue()),
                            task.owner(),imageRefs(approved.view().path("assetRefs")));
                    return working;
                });
        // 仅在本次签名申请受理事务里留原店事实；不从日后现店或旧记录回填。
        if("ACCEPTED".equals(payload.path("state").asText()))
            publicationApplication.recordSiteOrigin(payload.path("accepted").path("applicationId").textValue(),
                    actor.company(),actor.owner(),actor.originalStore(),actor.broker(),task.id());
        result.put("status","SUCCEEDED").set("payload",payload);
        return done();
    }

    private Transition sourceForSave(MarketingDraftJdbcStore.Task task, JsonNode request, ObjectNode result, Instant now) {
        JsonNode input = task.initial().path("payload");
        JsonNode listingRef = input.path("listingRef");
        var previous = input.has("expectedDraft") ? exactDraft(input.path("expectedDraft"), task.owner()) : null;
        if (input.has("expectedDraft") && previous == null) return draftUnavailable(result);
        if (previous != null && hasImages(previous) && !canRestartImageDraft(task, previous, input)) {
            return imagesRequireResubmit(result);
        }
        JsonNode source = listingObservation(task, request, listingRef, CREATE_PURPOSE, now);
        if (source == null) return sourceFailure(request, result);
        var handoff=com.bkanent.common.authz.HrHandoffStoreContinuation.parse(task.run());
        if(handoff!=null&&!wireExactContinuation(handoff,listingRef,source))return draftUnavailable(result);
        String id = previous == null ? "mwd-" + UUID.randomUUID() : previous.id();
        long revision = previous == null ? 1 : Math.incrementExact(previous.version());
        if (previous == null) store.newDraft(id, task.owner());
        JsonNode draft = newRevision(id, revision, input, listingRef, source, now);
        if (input.has("bodyProvenance") && publicationBodyOrigin == null)
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        boolean unchangedExplicitClear=previous!=null&&!input.has("bodyProvenance")
                &&canRestartImageDraft(task,previous,input)&&previous.view().path("body").equals(draft.path("body"));
        if (publicationBodyOrigin != null && !unchangedExplicitClear) publicationBodyOrigin.recordSave(task,draft,now);
        result.put("status", "SUCCEEDED").set("payload", draft);
        return done();
    }

    private Transition decide(MarketingDraftJdbcStore.Task task, JsonNode request, ObjectNode result, Instant now, Actor actor) {
        JsonNode payload = request.path("payload");
        if (!OffsetDateTime.parse(task.checkpoint().path("payload").path("expiresAt").textValue()).toInstant().isAfter(now)) {
            return fail(result, "DRAFT_REVIEW_EXPIRED", "The marketing review has expired", "NONE");
        }
        var draft = activeDraft(task);
        if (draft == null) return draftUnavailable(result);
        if (task.stage() == Stage.REVIEW && SUBMIT_WITH_IMAGES.equals(task.action())
                && !images.lockCurrentReviewPublications(imageRefs(draft.view().path("assetRefs")), task.owner())) {
            // 旧图版或共享权限变更后，不能记录旧决定，也不能触发后续房源复核。
            releaseReview(draft);
            return imageSelectionChanged(result);
        }
        ObjectNode state = task.state().deepCopy();
        String decision = payload.path("decision").textValue();
        var details = mapper.createObjectNode();
        details.set("decision", payload);
        if (task.stage() == Stage.REVIEW && MarketingReturnLineage.ACTION.equals(task.action())
                && ("RETURN_FOR_CHANGES".equals(decision) || "APPROVE".equals(decision))
                && actor.hasOriginalOrganization() && actor.run().equals(task.workflow())
                && request.path("messageId").equals(payload.path("decisionId"))) {
            // 部门只取当前已验证的服务身份；跨组织续办不冒充原命令，历史决定不补写。
            details.putObject("APPROVE".equals(decision) ? "authenticatedApprovalScope" : "authenticatedReturnScope")
                    .put("company", actor.company()).put("department", actor.department())
                    .put("waitMessage", request.path("inReplyTo").textValue()).put("contentHash", draft.hash());
        }
        if (task.stage() == Stage.PRICE && MarketingReturnLineage.ACTION.equals(task.action())
                && "KEEP_DRAFT_PRICE".equals(decision) && actor.hasOriginalOrganization()
                && actor.run().equals(task.workflow()) && request.path("messageId").equals(payload.path("decisionId"))) {
            details.putObject("authenticatedPriceScope").put("company", actor.company()).put("department", actor.department())
                    .put("waitMessage", request.path("inReplyTo").textValue()).put("contentHash", draft.hash())
                    .put("originalApproval", task.state().at("/reviewDecision/approvalId").textValue())
                    .put("noticeRequest", task.checkpoint().path("inReplyTo").textValue());
        }
        audit(task, request, "HUMAN_DECISION", payload.path("approvalId").textValue(), payload.path("decisionId").textValue(),
                null, details, now);
        if (task.stage() == Stage.REVIEW && "RETURN_FOR_CHANGES".equals(decision)) {
            releaseReview(draft);
            return fail(result, "DRAFT_RETURNED", "Draft returned for changes", "NONE");
        }
        state.set(task.stage() == Stage.REVIEW ? "reviewDecision" : "priceDecision", payload);
        return waitForSource(result, task.stage() == Stage.REVIEW ? Stage.REVIEW_SOURCE : Stage.PRICE_SOURCE,
                draft.view().path("listingSnapshot").path("listingRef"), CONFIRM_PURPOSE, state);
    }

    private Transition sourceForReview(MarketingDraftJdbcStore.Task task, JsonNode request, ObjectNode result, Instant now, Actor actor) {
        boolean licensed = SUBMIT_WITH_LICENSED_IMAGES.equals(task.action());
        var input = task.initial().path("payload");
        var target = licensed ? lockLicensedTarget(input, MarketingDraftWorkflowHandler.REVIEW) : null;
        var draft = activeDraft(task);
        if (draft == null) return draftUnavailable(result);
        if (licensed && target == null) {
            releaseReview(draft);
            return imageUseNotVerified(result);
        }
        JsonNode listingRef = draft.view().path("listingSnapshot").path("listingRef");
        JsonNode source = listingObservation(task, request, listingRef, CONFIRM_PURPOSE, now);
        if (source == null) {
            releaseReview(draft);
            return sourceFailure(request, result);
        }
        JsonNode original = draft.listingSnapshot();
        var handoff=com.bkanent.common.authz.HrHandoffStoreContinuation.parse(task.run());
        if(handoff!=null&&(!wireExactContinuation(handoff,listingRef,source)||!sameSource(original,source))){
            releaseReview(draft);
            return draftUnavailable(result);
        }
        boolean priceChanged = !samePrice(original, source);
        // Only public facts available in this 1.0 snapshot participate; a same-price fingerprint change is ambiguous.
        if (!original.path("facts").equals(source.path("facts")) || (!priceChanged && !sameSource(original, source))) {
            releaseReview(draft);
            return fail(result, "DRAFT_FACTS_CHANGED", "Listing facts changed; save and submit the draft again", "NONE");
        }
        if (SUBMIT_WITH_IMAGES.equals(task.action()) || licensed) {
            // A review may have opened before the current copy rule was rolled out.
            if (AiImageClaims.misrepresents(draft.view())) {
                releaseReview(draft);
                return imageCopyMisrepresented(result);
            }
            // The onsite image path cannot carry approval, selection or rights into a price rewrite.
            if (priceChanged) {
                releaseReview(draft);
                return imagesRequireResubmit(result);
            }
            var refs = imageRefs(draft.view().path("assetRefs"));
            var bindings = licensed ? licensedBindings(target, input, task.owner(), refs, task.state()) : List.<LicensedBinding>of();
            if (bindings == null) {
                releaseReview(draft);
                return imageUseNotVerified(result);
            }
            if (!licensed && !images.lockCurrentReviewPublications(refs, task.owner())) {
                releaseReview(draft);
                return imageSelectionChanged(result);
            }
            if (artifacts == null || !artifacts.matchesManifest(draft.id(), draft.version(), draft.view())
                    || refs.stream().anyMatch(ref -> artifacts.read(draft.id(), draft.version(), ref) == null)) {
                releaseReview(draft);
                return fail(result, "DRAFT_IMAGE_PREVIEW_UNAVAILABLE", "A frozen labeled review image is missing", "NONE");
            }
            Instant verifiedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
            if (!draft.reviewExpiresAt().isAfter(verifiedAt)) return draftUnavailable(result);
            var approved = approve(task, result, draft, source, verifiedAt);
            for (var binding : bindings) {
                publicationRights.activatePreReviewRight(target, binding.use(), binding.rightId(), draft.version(), draft.hash());
            }
            return approved;
        }
        if (task.stage() == Stage.REVIEW_SOURCE) {
            return priceChanged ? priceWait(task, result, draft, listingRef, source, request, now, actor) : approve(task, result, draft, source, now);
        }
        JsonNode noticed = task.state().path("noticedSource");
        if (!sameSource(noticed, source)) {
            if (priceChanged) return priceWait(task, result, draft, listingRef, source, request, now, actor);
            return reviewWait(task, result, draft.view(), now);
        }
        JsonNode choice = task.state().path("priceDecision");
        if ("UPDATE_DRAFT_PRICE".equals(choice.path("decision").textValue())) {
            JsonNode revision = newRevision(draft.id(), Math.incrementExact(draft.version()), choice.path("answers"), listingRef, source, now);
            if (publicationBodyOrigin != null) publicationBodyOrigin.recordUnprovenEdit(task,revision,now);
            return reviewWait(task, result, revision, now);
        }
        ObjectNode retained = mapper.createObjectNode();
        retained.set("draftPrice", draft.view().path("listingSnapshot").path("askingPrice"));
        retained.set("listingSnapshot", projectSource(listingRef, source));
        retained.set("decision", choice);
        audit(task, request, "PRICE_RETAINED", null, null, null, retained, now);
        return approve(task, result, draft, source, now);
    }

    private Transition approve(MarketingDraftJdbcStore.Task task, ObjectNode result, MarketingDraftJdbcStore.Draft draft,
                               JsonNode source, Instant now) {
        String approvalId = task.state().path("reviewDecision").path("approvalId").textValue();
        store.approval(task, draft, approvalId, source, now);
        releaseReview(draft);
        result.put("status", "SUCCEEDED").putObject("payload").put("approvalId", approvalId)
                .put("approvedAt", now.toString()).set("draft", draft.view());
        return done();
    }

    private Channel lockLicensedTarget(JsonNode input, String operation) {
        if (publicationRights == null) return null;
        var target = input.path("publicationTarget");
        try {
            return publicationRights.lockPreReviewTarget(Long.parseLong(target.path("accountId").textValue()),
                    target.path("bindingVersion").longValue(), operation);
        } catch (CampaignDomainException | IllegalArgumentException denied) {
            return null;
        }
    }

    /** Resolves proof IDs only from server storage. A waiting review retains the same complete set of proofs. */
    private List<LicensedBinding> licensedBindings(Channel channel, JsonNode input, long owner, List<ImageRef> requested,
                                                    JsonNode state) {
        if (!requested.equals(imageRefs(input.path("selectedAssets")))) return null;
        var ref = input.path("draft");
        var working = new DraftRef(ref.path("contentId").textValue(), ref.path("revision").longValue(),
                ref.path("contentHash").textValue());
        Map<UUID, String> pinned = new LinkedHashMap<>();
        if (state != null) {
            var fields = state.path("licensedRights").fields();
            fields.forEachRemaining(field -> pinned.put(UUID.fromString(field.getKey()), field.getValue().textValue()));
            if (pinned.isEmpty()) return null;
        }
        var required = images.lockContinuationSelection(working, owner, requested, pinned.keySet());
        if (required.isEmpty() || state != null && required.get().size() != pinned.size()) return null;
        try {
            return required.get().stream().map(image -> {
                if (state != null && !pinned.containsKey(image.imageUuid())) {
                    throw CampaignDomainException.forbidden("draft image rights binding changed");
                }
                var use = new PreReviewUse(working.contentId(), working.revision(), working.contentHash(), owner,
                        image.imageUuid().toString(), image.version(), image.contentHash());
                return new LicensedBinding(use, publicationRights.lockPreReviewRight(channel, use, pinned.get(image.imageUuid())));
            }).toList();
        } catch (CampaignDomainException denied) {
            return null;
        }
    }

    private Transition imageUseNotVerified(ObjectNode result) {
        return fail(result, "DRAFT_IMAGE_USE_NOT_VERIFIED",
                "Image rights could not be verified for this target. Obtain exact use rights or replace the image and submit a new revision.",
                "NONE");
    }

    private record LicensedBinding(PreReviewUse use, String rightId) { }

    private Transition reviewWait(MarketingDraftJdbcStore.Task task, ObjectNode result, JsonNode draft, Instant now) {
        JsonNode ref = draft.path("ref");
        ObjectNode payload = humanWait(task, result, REVIEW_DRAFT, ref, now, "APPROVE", "RETURN_FOR_CHANGES");
        payload.putObject("view").set("draft", draft);
        return new Transition(Stage.REVIEW, mapper.createObjectNode().set("draft", ref));
    }

    private Transition priceWait(MarketingDraftJdbcStore.Task task, ObjectNode result, MarketingDraftJdbcStore.Draft draft,
                                 JsonNode listingRef, JsonNode source, JsonNode request, Instant now, Actor actor) {
        JsonNode ref = draft.view().path("ref");
        ObjectNode payload = humanWait(task, result, RESOLVE_PRICE, ref, now, "KEEP_DRAFT_PRICE", "UPDATE_DRAFT_PRICE");
        ObjectNode view = payload.putObject("view");
        view.set("draft", ref);
        view.set("draftPrice", draft.view().path("listingSnapshot").path("askingPrice"));
        view.set("currentListingSnapshot", projectSource(listingRef, source));
        var evidence = payload.deepCopy();
        if (MarketingReturnLineage.ACTION.equals(task.action()) && actor.hasOriginalOrganization()
                && actor.run().equals(task.workflow())) {
            evidence.putObject("authenticatedNoticeScope").put("company", actor.company()).put("department", actor.department());
        }
        audit(task, request, "PRICE_NOTICE", null, null, null, evidence, now);
        ObjectNode state = mapper.createObjectNode();
        state.set("draft", ref);
        state.set("reviewDecision", task.state().path("reviewDecision"));
        state.set("noticedSource", source);
        return new Transition(Stage.PRICE, state);
    }

    private ObjectNode humanWait(MarketingDraftJdbcStore.Task task, ObjectNode result, String action, JsonNode ref,
                                 Instant now, String... decisions) {
        Instant expires = now.plus(REVIEW_TTL);
        store.activeReview(ref.path("contentId").textValue(), task.id(), expires);
        ObjectNode payload = result.put("status", "WAITING_HUMAN").putObject("payload").put("challengeId", UUID.randomUUID().toString())
                .put("humanAction", action).put("expiresAt", expires.toString());
        payload.putObject("subject").put("resourceType", "marketing-draft").put("resourceId", ref.path("contentId").textValue())
                .put("revision", ref.path("revision").asText());
        var options = payload.putArray("allowedDecisions");
        for (String decision : decisions) options.add(decision);
        return payload;
    }

    private Transition waitForSource(ObjectNode result, Stage stage, JsonNode ref, String purpose, JsonNode state) {
        result.put("status", "WAITING_DOMAIN").putObject("payload").put("dependencyId", UUID.randomUUID().toString())
                .put("targetAgent", "listing-agent").put("action", "listing.snapshot.read").put("contractVersion", VERSION)
                .putObject("request").put("purpose", purpose).set("listingRef", ref);
        return new Transition(stage, state);
    }

    private JsonNode listingObservation(MarketingDraftJdbcStore.Task task, JsonNode request, JsonNode ref, String purpose, Instant now) {
        JsonNode dependency = task.checkpoint().path("payload").path("request");
        if (!purpose.equals(dependency.path("purpose").textValue()) || !ref.equals(dependency.path("listingRef"))) {
            throw invalidCheckpoint();
        }
        JsonNode outcome = request.path("payload").path("outcome");
        JsonNode snapshot = null;
        if ("SUCCEEDED".equals(outcome.path("status").textValue()) && "AVAILABLE".equals(outcome.path("payload").path("status").textValue())) {
            snapshot = outcome.path("payload").path("snapshot");
            if (!ref.path("sourceId").equals(snapshot.path("listingId")) || !"ON_SALE".equals(snapshot.path("listingStatus").textValue())) {
                throw invalidCheckpoint();
            }
        }
        ObjectNode evidence = mapper.createObjectNode().put("purpose", purpose).put("dependencyId", request.path("payload").path("dependencyId").textValue());
        evidence.set("outcome", outcome);
        audit(task, request, "LISTING_OBSERVATION", null, null, outcome.path("messageId").textValue(), evidence, now);
        return snapshot;
    }

    private JsonNode newRevision(String id, long version, JsonNode copy, JsonNode ref, JsonNode source, Instant now) {
        ObjectNode draft = mapper.createObjectNode().put("title", copy.path("title").textValue()).put("body", copy.path("body").textValue())
                .put("assetHash", EMPTY_ASSET_HASH);
        draft.set("listingSnapshot", projectSource(ref, source));
        draft.putArray("assetRefs");
        return persistRevision(id, version, draft, source, now);
    }

    private JsonNode newImageRevision(MarketingDraftJdbcStore.Draft previous, List<ReviewedImageArtifacts.Artifact> rendered, Instant now) {
        ObjectNode draft = previous.view().deepCopy();
        draft.remove("ref");
        var assets = draft.putArray("assetRefs");
        rendered.forEach(artifact -> addImageRef(assets, artifact.source()));
        draft.put("assetHash", ReviewedImageArtifacts.manifestHash(assets,
                rendered.stream().map(ReviewedImageArtifacts.Artifact::renderedHash).toList()));
        long next = Math.incrementExact(previous.version());
        var persisted = persistRevision(previous.id(), next, draft, previous.listingSnapshot(), now);
        artifacts.save(previous.id(), next, rendered);
        return persisted;
    }

    private static void addImageRef(ArrayNode assets, ImageRef image) {
        var asset = assets.addObject().put("assetId", image.imageUuid().toString()).put("contentHash", image.contentHash());
        putWireLong(asset, "version", image.version());
    }

    private static List<ImageRef> imageRefs(JsonNode assets) {
        return assets.valueStream().map(asset -> {
            JsonNode version = asset.path("version");
            if (!version.isIntegralNumber() || !version.canConvertToLong()) throw new IllegalArgumentException("Invalid image version");
            return new ImageRef(UUID.fromString(asset.path("assetId").textValue()), version.longValue(),
                    asset.path("contentHash").textValue());
        }).toList();
    }

    private boolean canRestartImageDraft(MarketingDraftJdbcStore.Task task, MarketingDraftJdbcStore.Draft draft,
                                         JsonNode input) {
        // Only an explicit text-only restart of this run's draft; never copy previous image or review facts.
        return input.path("clearImages").asBoolean()
                && (draft.reviewExpiresAt() == null || !draft.reviewExpiresAt().isAfter(clock.instant()))
                && !store.approved(draft)
                && store.originatedInRun(draft.id(), task.owner(), task.run(), task.session());
    }

    private static boolean hasImages(MarketingDraftJdbcStore.Draft draft) {
        return !draft.view().path("assetRefs").isEmpty();
    }

    private JsonNode persistRevision(String id, long version, ObjectNode draft, JsonNode source, Instant now) {
        var ref = reference(id, version, draft);
        store.revision(id, version, ref.contentHash(), draft, source, now);
        return draft;
    }

    private DraftRef reference(String id, long version, ObjectNode draft) {
        String hash = sha256(canonical(draft).toString());
        ObjectNode revisionRef = draft.putObject("ref").put("contentId", id).put("contentHash", hash);
        // Match Jackson's normal wire parse so the fresh and replayed results have identical node types.
        putWireLong(revisionRef, "revision", version);
        return new DraftRef(id, version, hash);
    }

    private static void putWireLong(ObjectNode node, String key, long value) {
        if (value <= Integer.MAX_VALUE) node.put(key, (int) value);
        else node.put(key, value);
    }

    private static boolean wireExactContinuation(com.bkanent.common.authz.HrHandoffStoreContinuation handoff,JsonNode ref,JsonNode source){
        var listing=Long.toString(handoff.listing());
        return "legacy-local".equals(ref.path("sourceSystem").textValue())&&listing.equals(ref.path("sourceId").textValue())
                &&listing.equals(source.path("listingId").textValue())&&("listing-v"+handoff.listingVersion()).equals(source.path("listingVersion").textValue())
                &&"ON_SALE".equals(source.path("listingStatus").textValue());
    }

    private ObjectNode projectSource(JsonNode ref, JsonNode source) {
        ObjectNode snapshot = mapper.createObjectNode().put("sourceRevision", source.path("listingVersion").textValue())
                .put("contentHash", source.path("contentHash").textValue()).put("status", source.path("listingStatus").textValue())
                .put("observedAt", source.path("observedAt").textValue());
        snapshot.set("listingRef", ref);
        snapshot.putObject("askingPrice").put("currency", "CNY").put("amount", source.path("askingPriceYuan").textValue());
        return snapshot;
    }

    private MarketingDraftJdbcStore.Draft exactDraft(JsonNode ref, long owner) {
        String id = ref.path("contentId").asText();
        if (!CONTENT_ID.matcher(id).matches() || !ref.path("revision").canConvertToLong()) return null;
        var draft = store.lockDraft(id, owner);
        return draft != null && draft.version() == ref.path("revision").longValue()
                && draft.hash().equals(ref.path("contentHash").textValue()) ? draft : null;
    }

    private MarketingDraftJdbcStore.Draft activeDraft(MarketingDraftJdbcStore.Task task) {
        var draft = exactDraft(task.state().path("draft"), task.owner());
        // A lock wait can outlast the review lease; check expiry after the locking reads.
        return draft != null && task.id().equals(draft.activeReviewTask()) && !store.approved(draft)
                && draft.reviewExpiresAt().isAfter(clock.instant()) ? draft : null;
    }

    private void releaseReview(MarketingDraftJdbcStore.Draft draft) {
        store.activeReview(draft.id(), null, null);
    }

    private void audit(MarketingDraftJdbcStore.Task task, JsonNode request, String kind, String approval, String decision,
                       String dependency, JsonNode details, Instant now) {
        store.audit(task, request.path("messageId").textValue(), kind, approval, decision, dependency, details, now);
    }

    private static boolean sameSource(JsonNode first, JsonNode second) {
        return first.path("listingVersion").equals(second.path("listingVersion"))
                && first.path("contentHash").equals(second.path("contentHash")) && samePrice(first, second);
    }

    private static boolean samePrice(JsonNode first, JsonNode second) {
        return new BigDecimal(first.path("askingPriceYuan").textValue()).compareTo(new BigDecimal(second.path("askingPriceYuan").textValue())) == 0;
    }

    private ObjectNode result(JsonNode request, Instant now) {
        return mapper.createObjectNode().put("schemaVersion", VERSION).put("kind", "RESULT").put("messageId", UUID.randomUUID().toString())
                .put("workflowId", request.path("workflowId").textValue()).put("inReplyTo", request.path("messageId").textValue())
                .put("sourceAgent", AGENT).put("targetAgent", "supervisor").put("action", request.path("action").textValue())
                .put("contractVersion", request.path("contractVersion").textValue()).put("sentAt", now.toString());
    }

    private Transition sourceFailure(JsonNode request, ObjectNode result) {
        JsonNode outcome = request.path("payload").path("outcome");
        if ("FAILED".equals(outcome.path("status").textValue())) {
            String recovery = "SAFE_RETRY".equals(outcome.path("payload").path("recovery").textValue()) ? "SAFE_RETRY" : "NONE";
            return fail(result, "DRAFT_LISTING_SOURCE_FAILED", "Could not verify current listing facts", recovery);
        }
        return fail(result, "DRAFT_LISTING_UNAVAILABLE", "The listing is not available for this draft", "NONE");
    }

    private Transition draftUnavailable(ObjectNode result) {
        return fail(result, "DRAFT_NOT_AVAILABLE", "The requested draft revision is not available", "NONE");
    }

    private Transition imageSelectionChanged(ObjectNode result) {
        return fail(result, "DRAFT_IMAGE_SELECTION_CHANGED", "Select the exact current private image versions and submit again", "NONE");
    }

    private Transition imagesRequireResubmit(ObjectNode result) {
        return fail(result, "DRAFT_IMAGE_RESUBMIT_REQUIRED", "Save a new draft, explicitly select images and submit it for review", "NONE");
    }

    private Transition fail(ObjectNode result, String code, String message, String recovery) {
        result.put("status", "FAILED").putObject("payload").put("code", code).put("message", message).put("recovery", recovery);
        return done();
    }

    private Transition done() {
        return new Transition(Stage.DONE, mapper.createObjectNode());
    }

    private static A2aInputException invalidCheckpoint() {
        return new A2aInputException("INVALID_WORKFLOW_RESUME", "Marketing workflow correlation could not be verified");
    }

    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> fields = new TreeMap<>();
            node.fields().forEachRemaining(entry -> fields.put(entry.getKey(), entry.getValue()));
            ObjectNode sorted = mapper.createObjectNode();
            fields.forEach((key, value) -> sorted.set(key, canonical(value)));
            return sorted;
        }
        if (node.isArray()) {
            var sorted = mapper.createArrayNode();
            node.forEach(value -> sorted.add(canonical(value)));
            return sorted;
        }
        return node;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static AuthzException refreshConflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public enum SelectionUpdateState { NO_SELECTION, CURRENT, UPDATE_AVAILABLE, UNAVAILABLE }
    public record SelectionUpdate(SelectionUpdateState state, List<ImageRef> currentAssets,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            Boolean canReplacePendingReview) {
        public SelectionUpdate(SelectionUpdateState state, List<ImageRef> currentAssets) {
            this(state, currentAssets, null);
        }
    }

    public record RefreshResult(DraftRef draft, List<ImageRef> selectedAssets) { }
    record Actor(long owner, String run, String session, Long company, Long department, Long originalStore, Long broker) {
        Actor(long owner, String run, String session) { this(owner, run, session, null, null); }
        Actor(long owner,String run,String session,Long company,Long department) {
            this(owner,run,session,company,department,null,null);
        }

        boolean hasOriginalOrganization() { return company != null && company > 0 && department != null && department > 0; }
    }
    private record Transition(Stage stage, JsonNode state) { }
}
