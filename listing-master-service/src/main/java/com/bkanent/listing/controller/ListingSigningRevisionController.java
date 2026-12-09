package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningRegistrationService;
import com.bkanent.listing.service.ListingSigningReturnService;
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
public class ListingSigningRevisionController {
    private final ListingSigningReturnService returns;
    private final ListingSigningRegistrationService registrations;

    public ListingSigningRevisionController(ListingSigningReturnService returns,
                                            ListingSigningRegistrationService registrations) {
        this.returns = returns;
        this.registrations = registrations;
    }

    @PostMapping("/{signingId}/return")
    public ResponseEntity<ApiResponse<ListingSigningRegistrationService.RevisionReceipt>> sendBack(
            @PathVariable(name = "id") long id, @PathVariable(name = "signingId") UUID signingId,
            @RequestBody ListingSigningReturnService.Decision decision) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(returns.sendBack(id, signingId, decision)));
    }

    @PostMapping("/{signingId}/resubmit")
    public ResponseEntity<ApiResponse<ListingSigningRegistrationService.RevisionReceipt>> resubmit(
            @PathVariable(name = "id") long id, @PathVariable(name = "signingId") UUID signingId,
            @RequestBody ListingSigningRegistrationService.Correction correction) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(registrations.resubmit(id, signingId, correction)));
    }
}
