package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingTransferReviewQueueService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
public class ListingTransferReviewQueueController {
    private final ListingTransferReviewQueueService queue;

    public ListingTransferReviewQueueController(ListingTransferReviewQueueService queue) {
        this.queue = queue;
    }

    @GetMapping("/listings/transfer-review/queue")
    public ResponseEntity<ApiResponse<ListingTransferReviewQueueService.Page>> list(
            @RequestParam(name = "after", required = false) UUID after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(queue.list(after, limit)));
    }
}
