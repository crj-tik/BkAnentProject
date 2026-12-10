package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningCollaborationCorrectionService;
import com.bkanent.listing.service.ListingSigningCollaborationCorrectionService.ProposalView;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/registrations/{signingId}/collaboration-corrections")
public class ListingSigningCollaborationCorrectionController {
    private final ListingSigningCollaborationCorrectionService service;

    public ListingSigningCollaborationCorrectionController(ListingSigningCollaborationCorrectionService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<ProposalView>> prepare(@PathVariable(name = "id") long id,
            @PathVariable(name = "signingId") UUID signing, @RequestBody ListingSigningCollaborationCorrectionService.Propose in) {
        return reply(service.prepare(id, signing, in));
    }

    @GetMapping("/current")
    public ResponseEntity<ApiResponse<ProposalView>> current(@PathVariable(name = "id") long id,
            @PathVariable(name = "signingId") UUID signing, @RequestParam(name = "expectedRegistrationRevision") long revision) {
        return reply(service.read(id, signing, null, revision));
    }

    @GetMapping("/{proposalId}")
    public ResponseEntity<ApiResponse<ProposalView>> proposal(@PathVariable(name = "id") long id,
            @PathVariable(name = "signingId") UUID signing, @PathVariable(name = "proposalId") UUID proposal,
            @RequestParam(name = "expectedRegistrationRevision") long revision) {
        return reply(service.read(id, signing, proposal, revision));
    }

    private static ResponseEntity<ApiResponse<ProposalView>> reply(ProposalView value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));
    }
}
