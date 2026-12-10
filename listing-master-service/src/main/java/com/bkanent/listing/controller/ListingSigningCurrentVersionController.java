package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningCurrentVersionService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/listings")
public class ListingSigningCurrentVersionController {
    private final ListingSigningCurrentVersionService service;

    public ListingSigningCurrentVersionController(ListingSigningCurrentVersionService service) {
        this.service = service;
    }

    @GetMapping("/{id}/signing/registrations/{signingId}")
    public ResponseEntity<ApiResponse<ListingSigningCurrentVersionService.Projection>> current(
            @PathVariable(name = "id") long listingId, @PathVariable(name = "signingId") UUID signingId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.current(listingId, signingId)));
    }
    @GetMapping("/signing-review/queue")
    public ResponseEntity<ApiResponse<ListingSigningCurrentVersionService.QueuePage>> queue(
            @RequestParam(name = "after", required = false) UUID after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.reviewQueue(after, limit)));
    }
}
