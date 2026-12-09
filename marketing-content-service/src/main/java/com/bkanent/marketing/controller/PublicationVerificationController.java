package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.PublicationVerificationQuery;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PublicationVerificationController {
    private final PublicationVerificationQuery verification;

    public PublicationVerificationController(PublicationVerificationQuery verification) {
        this.verification = verification;
    }

    @GetMapping("/marketing/publication/unverified-attempts")
    public ResponseEntity<ApiResponse<PublicationVerificationQuery.Page>> unverified(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(verification.unverified(accountId, after, limit)));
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
