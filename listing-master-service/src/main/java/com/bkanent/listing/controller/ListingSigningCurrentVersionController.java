package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningCurrentVersionService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/registrations/{signingId}")
public class ListingSigningCurrentVersionController {
    private final ListingSigningCurrentVersionService service;

    public ListingSigningCurrentVersionController(ListingSigningCurrentVersionService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<ListingSigningCurrentVersionService.Projection>> current(
            @PathVariable(name = "id") long listingId, @PathVariable(name = "signingId") UUID signingId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.current(listingId, signingId)));
    }
}
