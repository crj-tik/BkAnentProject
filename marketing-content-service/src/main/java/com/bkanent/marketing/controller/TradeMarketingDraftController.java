package com.bkanent.marketing.controller;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.RagException;
import com.bkanent.marketing.draft.TradeMarketingDraftService;
import com.bkanent.marketing.draft.TradeMarketingDraftRecoveryService;
import com.bkanent.marketing.draft.TradeMarketingImageCandidateService;
import com.bkanent.marketing.draft.TradeMarketingImageFindingService;
import java.io.IOException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/marketing/drafts/v2/trade")
public class TradeMarketingDraftController {
    private final TradeMarketingDraftService drafts;
    private final TradeMarketingDraftRecoveryService recovery;
    private final TradeMarketingImageCandidateService images;
    private final TradeMarketingImageFindingService findings;
    private final ObjectReader findingReader;
    private final ObjectReader internalImageReviewReader;
    private final ObjectReader correctionReader;
    private final ObjectReader imageReader;
    private final ObjectReader packetReader;
    private final ObjectReader groupJsonReader;
    private final ObjectReader inputReader;
    private final ObjectReader convertReader;
    private final ObjectReader submitReader;
    private final ObjectReader decisionReader;

    public TradeMarketingDraftController(TradeMarketingDraftService drafts, TradeMarketingDraftRecoveryService recovery,
                                         TradeMarketingImageCandidateService images, TradeMarketingImageFindingService findings,
                                         ObjectMapper mapper) {
        this.drafts = drafts;
        this.recovery = recovery;
        this.images = images;
        this.findings = findings;
        this.correctionReader = mapper.readerFor(TradeMarketingDraftService.CorrectionRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.internalImageReviewReader = mapper.readerFor(TradeMarketingImageFindingService.InternalRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.findingReader = mapper.readerFor(TradeMarketingImageFindingService.FindingRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        this.packetReader = mapper.readerFor(TradeMarketingImageCandidateService.PacketRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.groupJsonReader = mapper.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.imageReader = mapper.readerFor(TradeMarketingImageCandidateService.Nomination.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.inputReader = mapper.readerFor(TradeMarketingDraftService.SaveRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.convertReader = mapper.readerFor(TradeMarketingDraftService.ConvertRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.submitReader = mapper.readerFor(TradeMarketingDraftService.SubmitRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.decisionReader = mapper.readerFor(TradeMarketingDraftService.DecisionRequest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
    }

    @PostMapping
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.DraftView>> save(@RequestBody JsonNode input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.save(readInput(input, inputReader))));
    }

    @GetMapping("/from-sale/{contentId}/revisions/{revision}/conversions")
    public ResponseEntity<ApiResponse<TradeMarketingDraftRecoveryService.ConversionPage>> conversions(
            @PathVariable(name = "contentId") String contentId, @PathVariable(name = "revision") long revision,
            @RequestParam(name = "contentHash") String hash, @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        var origin = new TradeMarketingDraftService.SaleOrigin(contentId, revision, hash);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(recovery.read(origin, page, pageSize)));
    }

    @PostMapping("/from-sale")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.DraftView>> fromSale(@RequestBody JsonNode input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(drafts.fromSale(readInput(input, convertReader))));
    }

    @GetMapping("/{draftId}/continuation")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.Continuation>> continuation(
            @PathVariable(name = "draftId") String id, @RequestParam(name = "revision") long revision,
            @RequestParam(name = "contentDigest") String digest) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.continuation(id, revision, digest)));
    }

    @PostMapping("/{draftId}/reviews")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.ReviewReceipt>> submitReview(
            @PathVariable(name = "draftId") String id, @RequestBody JsonNode input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(drafts.submitReview(id, readInput(input, submitReader))));
    }

    @GetMapping("/{draftId}/revisions/{revision}/review")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.ReviewReceipt>> readReview(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "revision") long revision) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.readReview(id, revision)));
    }

    @GetMapping("/handoff-inventory/open-drafts")
    public ResponseEntity<ApiResponse<TradeMarketingDraftRecoveryService.OpenDraftInventory>> openDraftInventory(
            @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(recovery.openDraftInventory(after, limit)));
    }

    @GetMapping("/handoff-inventory/pending-reviews")
    public ResponseEntity<ApiResponse<TradeMarketingDraftRecoveryService.PendingInventoryPage>> pendingInventory(
            @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(recovery.pendingInventory(after, limit)));
    }

    @GetMapping("/reviews/pending")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.PendingReviewPage>> pendingReviews(
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.pendingReviews(page, pageSize)));
    }

    @PostMapping("/{draftId}/reviews/decision")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.DecisionReceipt>> decideReview(
            @PathVariable(name = "draftId") String id, @RequestBody JsonNode input) {
        if (input != null && input.has("reason") && !input.path("reason").isTextual()) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(drafts.decideReview(id, readInput(input, decisionReader))));
    }

    @GetMapping("/{draftId}/revisions/{revision}/review/decision")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.DecisionReceipt>> readDecision(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "revision") long revision) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.readDecision(id, revision)));
    }

    @PostMapping("/{draftId}/image-candidates")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.Receipt>> nominateImage(
            @PathVariable(name = "draftId") String id, @RequestBody JsonNode input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(images.nominate(id, readInput(input, imageReader))));
    }

    @GetMapping("/{draftId}/image-candidates/{candidateId}")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.Receipt>> imageCandidate(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "candidateId") String candidate) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(images.read(id, candidate)));
    }

    @GetMapping("/{draftId}/image-candidates/{candidateId}/preview")
    public ResponseEntity<byte[]> previewImage(@PathVariable(name = "draftId") String id,
                                               @PathVariable(name = "candidateId") String candidate) {
        return png(images.preview(id, candidate));
    }

    @PostMapping(value = "/{draftId}/image-group-evidence", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupReceipt>> freezeImageGroup(
            @PathVariable(name = "draftId") String id, @RequestBody byte[] raw) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.freezeImageGroup(id, readGroupInput(raw))));
    }

    @GetMapping("/{draftId}/image-group-evidence/{groupId}")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupReceipt>> readImageGroup(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.readImageGroup(id, group)));
    }

    @GetMapping("/{draftId}/image-group-evidence/{groupId}/previews/{position}")
    public ResponseEntity<byte[]> readImageGroupPreview(@PathVariable(name = "draftId") String id,
            @PathVariable(name = "groupId") String group, @PathVariable(name = "position") int position) {
        return png(images.readImageGroupPreview(id, group, position));
    }

    @PostMapping(value = "/{draftId}/image-group-evidence/{groupId}/review-submission",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupSubmissionReceipt>> submitImageGroup(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group,
            @RequestBody byte[] raw) {
        var input = readGroupObject(raw, 5);
        var confirmation = input.path("confirmSubmit");
        // 只在收到显式 JSON true 时登记作者待审回执；字符串或数字不能代替确认。
        if (!confirmation.isBoolean() || !confirmation.booleanValue()) throw invalidGroupInput();
        var command = new TradeMarketingImageCandidateService.GroupSubmissionRequest(groupString(input, "requestId"),
                groupLong(input, "revision"), groupString(input, "contentDigest"), groupString(input, "groupHash"), true);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.submitImageGroup(id, group, command)));
    }

    @GetMapping("/{draftId}/image-group-evidence/{groupId}/review-submission")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupSubmissionView>> readImageGroupSubmission(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.readImageGroupSubmission(id, group)));
    }

    @GetMapping("/{draftId}/image-group-review-tasks/current")
    public ResponseEntity<ApiResponse<java.util.List<TradeMarketingImageCandidateService.GroupReviewTask>>> currentImageGroupReviewTasks(
            @PathVariable(name = "draftId") String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.currentImageGroupReviewTasks(id)));
    }

    @GetMapping("/{draftId}/image-group-evidence/{groupId}/review-readiness")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupReviewReadiness>> imageGroupReviewReadiness(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group,
            @RequestParam org.springframework.util.MultiValueMap<String, String> query) {
        // 一个送审号与一个有序摘要才是确切目标；不让重复参数覆盖选择。
        if (!query.keySet().equals(java.util.Set.of("submissionId", "groupHash"))
                || query.values().stream().anyMatch(values -> values.size() != 1)) throw invalidGroupInput();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.imageGroupReviewReadiness(id, group,
                        query.getFirst("submissionId"), query.getFirst("groupHash"))));
    }

    @PostMapping(value = "/{draftId}/image-group-evidence/{groupId}/internal-confirmation",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupConfirmationReceipt>> confirmImageGroupInternally(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group,
            @RequestBody byte[] raw) {
        var input=readGroupObject(raw,7,"internalMq");
        com.bkanent.marketing.campaign.MarketingHrInternalCaseMq.GroupRoute internal=null;
        if(input.has("internalMq")){
            var route=input.path("internalMq");
            if(!route.isObject()||route.size()!=3)throw invalidGroupInput();
            internal=new com.bkanent.marketing.campaign.MarketingHrInternalCaseMq.GroupRoute(groupLong(route,"departmentId"),
                groupLong(route,"operatorUserId"),groupLong(route,"reviewerUserId"));
        }
        var confirmation = input.path("humanReviewedDeidentification");
        // 人工确定的是整个图文组合，而不是任意一张或后端推断的默认决定。
        if (!confirmation.isBoolean() || !confirmation.booleanValue()) throw invalidGroupInput();
        var command = new TradeMarketingImageCandidateService.GroupConfirmationRequest(groupString(input, "requestId"),
                groupString(input, "submissionId"), groupLong(input, "revision"), groupString(input, "contentDigest"),
                groupString(input, "groupHash"), groupPreviewInput(input), true,internal);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.confirmImageGroupInternally(id, group, command)));
    }

    @GetMapping("/{draftId}/image-group-evidence/{groupId}/internal-confirmation")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupConfirmationView>> readImageGroupConfirmation(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.readImageGroupConfirmation(id, group)));
    }

    @PostMapping(value = "/{draftId}/image-group-evidence/{groupId}/source-proof",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupSourceReceipt>> verifyImageGroupSource(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group,
            @RequestBody byte[] raw) {
        var input = readGroupObject(raw, 6);
        var confirm = input.path("confirmRefresh");
        // 只接收精确引用及明确重查，不接收客户端提供的核验结论或有效期。
        if (!confirm.isBoolean() || !confirm.booleanValue()) throw invalidGroupInput();
        var command = new TradeMarketingImageCandidateService.GroupSourceRequest(groupString(input, "requestId"),
                groupLong(input, "revision"), groupString(input, "groupHash"), groupString(input, "submissionId"),
                groupString(input, "confirmationId"), true);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.verifyImageGroupSource(id, group, command)));
    }

    @PostMapping(value = "/{draftId}/image-group-evidence/{groupId}/findings", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupFindingReceipt>> returnImageGroupInternally(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group,
            @RequestBody byte[] raw) {
        var input = readGroupObject(raw, 8);
        var confirmed = input.path("confirmReturn");
        // 退回须人工明确提交已登记的原因；不收原件、自由文本或缺省决定。
        if (!confirmed.isBoolean() || !confirmed.booleanValue()) throw invalidGroupInput();
        TradeMarketingImageFindingService.FindingReason reason;
        try {
            reason = TradeMarketingImageFindingService.FindingReason.valueOf(groupString(input, "reason"));
        } catch (IllegalArgumentException invalid) {
            throw invalidGroupInput();
        }
        var command = new TradeMarketingImageCandidateService.GroupFindingRequest(groupString(input, "requestId"),
                groupString(input, "submissionId"), groupLong(input, "revision"), groupString(input, "contentDigest"),
                groupString(input, "groupHash"), groupPreviewInput(input), true, reason);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.returnImageGroupInternally(id, group, command)));
    }

    @GetMapping("/{draftId}/image-group-evidence/{groupId}/findings")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.GroupFindingView>> readImageGroupFinding(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "groupId") String group) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(images.readImageGroupFinding(id, group)));
    }

    private static java.util.List<String> groupPreviewInput(JsonNode input) {
        var hashes = input.path("previewSha256");
        if (!hashes.isArray() || hashes.size() != 2 || !hashes.get(0).isTextual() || !hashes.get(1).isTextual()) {
            throw invalidGroupInput();
        }
        return java.util.List.of(hashes.get(0).textValue(), hashes.get(1).textValue());
    }

    private JsonNode readGroupObject(byte[] raw,int fields){return readGroupObject(raw,fields,null);}
    private JsonNode readGroupObject(byte[] raw,int fields,String optional) {
        // 由原始 JSON 保留重复键判定，不折叠为最后一项。
        if (raw == null || raw.length == 0 || raw.length > 4096) throw invalidGroupInput();
        JsonNode input;
        try {
            input = groupJsonReader.readValue(raw);
        } catch (IOException invalid) {
            throw invalidGroupInput();
        }
        if(input==null||!input.isObject()||input.size()!=fields+(optional!=null&&input.has(optional)?1:0))throw invalidGroupInput();
        return input;
    }

    private TradeMarketingImageCandidateService.GroupRequest readGroupInput(byte[] raw) {
        var input = readGroupObject(raw, 4);
        var selected = input.path("images");
        if (!selected.isArray() || selected.size() != 2) throw invalidGroupInput();
        var ordered = new java.util.ArrayList<TradeMarketingImageCandidateService.GroupImage>(2);
        for (var item : selected) {
            if (!item.isObject() || item.size() != 5) throw invalidGroupInput();
            ordered.add(new TradeMarketingImageCandidateService.GroupImage(groupString(item, "candidateId"),
                    groupString(item, "imageUuid"), groupLong(item, "imageVersion"), groupString(item, "imageHash"),
                    groupString(item, "previewSha256")));
        }
        return new TradeMarketingImageCandidateService.GroupRequest(groupString(input, "requestId"),
                groupLong(input, "revision"), groupString(input, "contentDigest"), ordered);
    }

    private static String groupString(JsonNode input, String field) {
        if (!input.path(field).isTextual()) throw invalidGroupInput();
        return input.path(field).textValue();
    }

    private static long groupLong(JsonNode input, String field) {
        var value = input.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalidGroupInput();
        return value.longValue();
    }

    private static AuthzException invalidGroupInput() {
        return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
    }

    @PostMapping(value = "/{draftId}/image-review-packets", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.PacketReceipt>> submitImagePacket(
            @PathVariable(name = "draftId") String id, @RequestBody byte[] raw) {
        // 从原始请求验单图合约，避免先读为树时将重复候选号或预览摘要折叠为最后一项。
        TradeMarketingImageCandidateService.PacketRequest input;
        try {
            input = packetReader.readValue(raw);
        } catch (IOException invalid) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(images.submitPacket(id, input)));
    }

    @GetMapping("/{draftId}/image-review-packets/{packetId}")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.PacketReceipt>> readImagePacket(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "packetId") String packet) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(images.readPacket(id, packet)));
    }

    @GetMapping("/{draftId}/image-review-packets/{packetId}/preview")
    public ResponseEntity<byte[]> readImagePacketPng(@PathVariable(name = "draftId") String id,
                                                     @PathVariable(name = "packetId") String packet) {
        return png(images.readPacketPng(id, packet));
    }

    @GetMapping("/{draftId}/image-review-packets/{packetId}/replacement-options")
    public ResponseEntity<ApiResponse<TradeMarketingImageCandidateService.ReplacementPage>> replacementOptions(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "packetId") String packet,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(images.replacementOptions(id, packet, page, pageSize)));
    }

    @GetMapping("/image-review-packets/pending")
    public ResponseEntity<ApiResponse<TradeMarketingImageFindingService.PendingImagePage>> pendingImagePackets(
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "pageSize", defaultValue = "20") int pageSize) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(findings.pending(page, pageSize)));
    }

    @GetMapping("/{draftId}/image-review-packets/{packetId}/readiness")
    public ResponseEntity<ApiResponse<TradeMarketingImageFindingService.Readiness>> imagePacketReadiness(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "packetId") String packet) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(findings.readiness(id, packet)));
    }

    @GetMapping("/{draftId}/image-review-packets/{packetId}/use-status")
    public ResponseEntity<ApiResponse<TradeMarketingImageFindingService.UseStatus>> packetUseStatus(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "packetId") String packet) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(findings.useStatus(id, packet)));
    }

    @PostMapping("/{draftId}/image-review-packets/{packetId}/findings")
    public ResponseEntity<ApiResponse<TradeMarketingImageFindingService.Receipt>> recordImageFinding(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "packetId") String packet,
            @RequestBody JsonNode input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(findings.requestChanges(id, packet, readInput(input, findingReader))));
    }

    @PostMapping("/{draftId}/image-review-packets/{packetId}/internal-confirmation")
    public ResponseEntity<ApiResponse<TradeMarketingImageFindingService.InternalConfirmation>> confirmInternalImageReview(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "packetId") String packet,
            @RequestBody JsonNode input) {
        // 只有明确的 JSON 布尔确认可记为人工复核，不把字符串或数字当成确认。
        if (input == null || !input.path("humanReviewedDeidentification").isBoolean()) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(findings.confirmInternal(id, packet, readInput(input, internalImageReviewReader))));
    }

    @PostMapping("/{draftId}/image-review-packets/{packetId}/revisions")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.DraftView>> reviseAfterFinding(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "packetId") String packet,
            @RequestBody JsonNode input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(drafts.reviseFromFinding(id, packet, readInput(input, correctionReader))));
    }

    private static ResponseEntity<byte[]> png(TradeMarketingImageCandidateService.Preview preview) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate()).contentType(MediaType.IMAGE_PNG)
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Disposition", "inline; filename=ai-preview.png")
                .header("Content-Security-Policy", "default-src 'none'; sandbox")
                .header("X-Marketing-Preview-SHA256", preview.sha256())
                .body(preview.png());
    }

    private static <T> T readInput(JsonNode input, ObjectReader reader) {
        if (input == null || !input.isObject()) throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        try {
            return reader.readValue(input);
        } catch (IOException invalid) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
    }

    @GetMapping("/{draftId}")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.DraftView>> read(
            @PathVariable(name = "draftId") String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.read(id, null)));
    }

    @GetMapping("/{draftId}/revisions/{revision}")
    public ResponseEntity<ApiResponse<TradeMarketingDraftService.DraftView>> revision(
            @PathVariable(name = "draftId") String id, @PathVariable(name = "revision") long revision) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.read(id, revision)));
    }

    @ExceptionHandler(AuthzException.class)
    ResponseEntity<ApiResponse<Void>> auth(AuthzException error) {
        return ResponseEntity.status(error.code().httpStatus()).cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail(error.code().name(), "无法处理该草稿或其复核记录"));
    }

    @ExceptionHandler(RagException.class)
    ResponseEntity<ApiResponse<Void>> source(RagException error) {
        int status = switch (error.code()) {
            case INVALID_ARGUMENT -> 400;
            case AUTHENTICATION_FAILED, AUTHENTICATION_EXPIRED -> 401;
            case FORBIDDEN -> 403;
            case SOURCE_VERSION_CONFLICT -> 409;
            default -> 503;
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail(error.code().name(), "当前房源用途未通过复核，没有保存本次请求"));
    }
}
