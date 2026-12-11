package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.PublicationLossQuery;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PublicationLossController {
    private final PublicationLossQuery losses;

    public PublicationLossController(PublicationLossQuery losses) {
        this.losses = losses;
    }

    @GetMapping("/marketing/publication/losses")
    public ResponseEntity<ApiResponse<PublicationLossQuery.Page>> listMine(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(losses.listMine(accountId, after, limit)));
    }

    @GetMapping("/marketing/publication/handoff-inventory/open-losses")
    public ResponseEntity<ApiResponse<PublicationLossQuery.InventoryPage>> openInventory(
            @RequestParam(name = "accountId") long accountId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(losses.openInventory(accountId, after, limit)));
    }

    @GetMapping("/marketing/publication/losses/{lossId}")
    public ResponseEntity<ApiResponse<PublicationLossQuery.Details>> get(@PathVariable(name = "lossId") String lossId) {
        return losses.find(lossId).map(item -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(item)))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }
}
