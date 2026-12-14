package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingTransferEvidenceService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/registrations/{signingId}/transfer-submissions")
public class ListingTransferEvidenceController {
    private final ListingTransferEvidenceService service;

    public ListingTransferEvidenceController(ListingTransferEvidenceService service) { this.service = service; }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingTransferEvidenceService.Receipt>> submit(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing,
            @RequestBody ListingTransferEvidenceService.Submission submission) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.submit(listing, signing, submission)));
    }

    // 独立路径保证混部时旧实例明确拒绝，不把补正静默转成普通补件。
    @PostMapping("/correct-returned")
    public ResponseEntity<ApiResponse<ListingTransferEvidenceService.Receipt>> correctReturned(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing,
            @RequestBody ListingTransferEvidenceService.Submission submission) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(service.correctReturned(listing, signing, submission)));
    }

    @GetMapping("/current")
    public ResponseEntity<ApiResponse<ListingTransferEvidenceService.Current>> current(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.current(listing, signing)));
    }
}
