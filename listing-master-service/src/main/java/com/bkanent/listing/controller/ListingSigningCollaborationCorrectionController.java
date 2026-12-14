package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningCollaborationCorrectionService;
import com.bkanent.listing.service.ListingSigningCollaborationCorrectionService.ProposalView;
import com.bkanent.listing.service.ListingSigningRegistrationService.RevisionReceipt;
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

    @PostMapping("/{proposalId}/confirmation")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationCorrectionService.ConfirmationView>> confirm(
            @PathVariable(name = "id") long id, @PathVariable(name = "signingId") UUID signing,
            @PathVariable(name = "proposalId") UUID proposal, @RequestBody ListingSigningCollaborationCorrectionService.Confirm in) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.confirm(id, signing, proposal, in)));
    }

    @GetMapping("/{proposalId}/confirmation")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationCorrectionService.ConfirmationView>> confirmation(
            @PathVariable(name = "id") long id, @PathVariable(name = "signingId") UUID signing, @PathVariable(name = "proposalId") UUID proposal,
            @RequestParam(name = "expectedRegistrationRevision") long revision,
            @RequestParam(name = "expectedProposalVersion") long version) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                service.readConfirmation(id, signing, proposal, revision, version)));
    }

    @GetMapping("/{proposalId}/resubmit-qualification")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationCorrectionService.ResubmitQualification>> resubmitQualification(
            @PathVariable(name = "id") long id, @PathVariable(name = "signingId") UUID signing,
            @PathVariable(name = "proposalId") UUID proposal,
            @RequestParam(name = "expectedRegistrationRevision") long revision,
            @RequestParam(name = "expectedProposalVersion") long version) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                service.resubmitQualification(id, signing, proposal, revision, version)));
    }

    @PostMapping("/{proposalId}/resubmit")
    public ResponseEntity<ApiResponse<RevisionReceipt>> resubmit(
            @PathVariable(name = "id") long id, @PathVariable(name = "signingId") UUID signing,
            @PathVariable(name = "proposalId") UUID proposal, @RequestBody ListingSigningCollaborationCorrectionService.Resubmit in) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.resubmit(id, signing, proposal, in)));
    }

    private static ResponseEntity<ApiResponse<ProposalView>> reply(ProposalView value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));
    }
}
