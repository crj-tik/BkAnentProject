package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingTransferCompletionService;
import com.bkanent.listing.service.ListingTransferEvidenceService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/registrations/{signingId}/transfer-review")
public class ListingTransferCompletionController {
    private final ListingTransferCompletionService service;

    public ListingTransferCompletionController(ListingTransferCompletionService service) { this.service = service; }

    @GetMapping("/current")
    public ResponseEntity<ApiResponse<ListingTransferEvidenceService.Current>> review(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.review(listing, signing)));
    }

    @GetMapping("/completion")
    public ResponseEntity<ApiResponse<ListingTransferCompletionService.Receipt>> completion(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing) {
        return service.completion(listing, signing)
                .map(receipt -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt)))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }

    @PostMapping("/terminate")
    public ResponseEntity<ApiResponse<ListingTransferCompletionService.TerminationReceipt>> terminate(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing,
            @RequestBody ListingTransferCompletionService.Termination command) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(service.terminate(listing, signing, command)));
    }

    @PostMapping("/return")
    public ResponseEntity<ApiResponse<ListingTransferCompletionService.ReturnReceipt>> returnEvidence(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing,
            @RequestBody ListingTransferCompletionService.Decision decision) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.returnEvidence(listing, signing, decision)));
    }

    @PostMapping("/confirm")
    public ResponseEntity<ApiResponse<ListingTransferCompletionService.Receipt>> confirm(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing,
            @RequestBody ListingTransferCompletionService.Decision decision) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.confirm(listing, signing, decision)));
    }
}
