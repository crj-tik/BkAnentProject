package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.PublicationVerificationQuery;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PublicationVerificationController {
    private final PublicationVerificationQuery verification;

    public PublicationVerificationController(PublicationVerificationQuery verification) {
        this.verification = verification;
    }

    @GetMapping("/marketing/publication/trade-cases/{draftId}/revisions/{revision}/queue-receipt")
    public ResponseEntity<ApiResponse<PublicationVerificationQuery.CaseQueueReceipt>> caseQueueReceiptForRevision(
            @PathVariable(name = "draftId") String draftId, @PathVariable(name = "revision") long revision) {
        return verification.caseQueueReceiptForRevision(draftId, revision)
                .map(receipt -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt)))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/marketing/publication/channels/{accountId}/trade-cases/{draftId}/queue-receipt")
    public ResponseEntity<ApiResponse<PublicationVerificationQuery.CaseQueueReceipt>> caseQueueReceipt(
            @PathVariable(name = "accountId") long accountId, @PathVariable(name = "draftId") String draftId,
            @RequestParam(name = "expectedBindingVersion") long expectedBindingVersion,
            @RequestParam(name = "decisionId") String decisionId) {
        return verification.caseQueueReceipt(accountId, expectedBindingVersion, draftId, decisionId)
                .map(receipt -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt)))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/marketing/publication/unverified-attempts")
    public ResponseEntity<ApiResponse<PublicationVerificationQuery.Page>> unverified(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(verification.unverified(accountId, after, limit)));
    }

    @GetMapping("/marketing/publication/channels/{accountId}/trade-cases/group-queue/{messageKey}/image-right-losses")
    public ResponseEntity<ApiResponse<PublicationVerificationQuery.GroupQueueLossView>> groupQueueImageLosses(
            @PathVariable(name = "accountId") long accountId, @PathVariable(name = "messageKey") String messageKey) {
        return verification.groupQueueImageLosses(accountId, messageKey)
                .map(view -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view)))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/marketing/publication/group-queue-image-right-losses")
    public ResponseEntity<ApiResponse<PublicationVerificationQuery.GroupQueueLossPage>> groupQueueImageLossPage(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(verification.groupQueueImageLossPage(accountId, after, limit)));
    }

    @GetMapping("/marketing/publication/unlinked-not-published")
    public ResponseEntity<ApiResponse<PublicationVerificationQuery.CorrectedPage>> unlinkedNotPublished(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(verification.unlinkedNotPublished(accountId, after, limit)));
    }
}
