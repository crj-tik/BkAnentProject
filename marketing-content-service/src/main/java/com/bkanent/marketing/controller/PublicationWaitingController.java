package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.PublicationWaitingQuery;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PublicationWaitingController {
    private final PublicationWaitingQuery waiting;

    public PublicationWaitingController(PublicationWaitingQuery waiting) { this.waiting = waiting; }

    @GetMapping("/marketing/publication/handoff-inventory/waiting-plans")
    public ResponseEntity<ApiResponse<PublicationWaitingQuery.Inventory>> inventory(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(waiting.inventory(accountId, after, limit)));
    }

    @GetMapping("/marketing/publication/waiting-plans")
    public ResponseEntity<ApiResponse<PublicationWaitingQuery.Page>> waiting(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(waiting.forAccount(accountId, after, limit)));
    }

    @GetMapping("/marketing/publication/waiting-resend-plans")
    public ResponseEntity<ApiResponse<PublicationWaitingQuery.Page>> waitingResend(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(waiting.forResendAccount(accountId, after, limit)));
    }
}
