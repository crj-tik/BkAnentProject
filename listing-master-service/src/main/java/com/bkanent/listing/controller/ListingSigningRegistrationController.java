package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningRegistrationService;
import com.bkanent.listing.service.ListingSigningPrecheckService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/drafts")
public class ListingSigningRegistrationController {
    private final ListingSigningRegistrationService service;

    public ListingSigningRegistrationController(ListingSigningRegistrationService service) { this.service = service; }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingSigningRegistrationService.DraftReceipt>> draft(@PathVariable(name = "id") long id,
            @RequestBody ListingSigningPrecheckService.Input input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.draft(id, input)));
    }

    @PostMapping("/{draftId}/submit")
    public ResponseEntity<ApiResponse<ListingSigningRegistrationService.SigningReceipt>> submit(@PathVariable(name = "id") long id,
            @PathVariable(name = "draftId") UUID draftId, @RequestBody ListingSigningRegistrationService.Submission submission) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.submit(id, draftId, submission)));
    }
}
