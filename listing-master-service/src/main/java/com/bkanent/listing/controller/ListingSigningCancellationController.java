package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningCancellationService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/registrations")
public class ListingSigningCancellationController {
    private final ListingSigningCancellationService service;

    public ListingSigningCancellationController(ListingSigningCancellationService service) {
        this.service = service;
    }

    @PostMapping("/{signingId}/cancel")
    public ResponseEntity<ApiResponse<ListingSigningCancellationService.Receipt>> cancel(
            @PathVariable(name = "id") long id, @PathVariable(name = "signingId") UUID signingId,
            @RequestBody ListingSigningCancellationService.Decision decision) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.cancel(id, signingId, decision)));
    }
}
