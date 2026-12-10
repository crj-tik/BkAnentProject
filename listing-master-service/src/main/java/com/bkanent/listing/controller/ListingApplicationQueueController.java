package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.model.ListingApplicationQueuePage;
import com.bkanent.listing.service.ListingApplicationService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/listings/application-review/queue")
public class ListingApplicationQueueController {
    private final ListingApplicationService service;

    public ListingApplicationQueueController(ListingApplicationService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<ListingApplicationQueuePage>> queue(
            @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.reviewQueue(after, limit)));
    }
}
