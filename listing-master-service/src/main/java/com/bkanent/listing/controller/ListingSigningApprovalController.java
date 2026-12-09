package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningApprovalService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/registrations/{signingId}/approve")
public class ListingSigningApprovalController {
    private final ListingSigningApprovalService service;

    public ListingSigningApprovalController(ListingSigningApprovalService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingSigningApprovalService.Receipt>> approve(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing,
            @RequestBody ListingSigningApprovalService.Decision input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.approve(listing, signing, input)));
    }
}
