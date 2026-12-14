package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningCollaborationService;
import com.bkanent.listing.service.ListingSigningCollaborationCorrectionService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/collaborations")
public class ListingSigningCollaborationController {
    private final ListingSigningCollaborationService service;

    private final ListingSigningCollaborationCorrectionService correction;

    public ListingSigningCollaborationController(ListingSigningCollaborationService service,
                                                  ListingSigningCollaborationCorrectionService correction) {
        this.service = service;
        this.correction = correction;
    }

    @GetMapping("/{collaborationId}/correction-prepare-qualification")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationCorrectionService.PrepareQualification>> correctionPrepareQualification(
            @PathVariable(name = "id") long id, @PathVariable(name = "collaborationId") UUID collaborationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                correction.prepareQualification(id, collaborationId)));
    }

    @GetMapping("/{collaborationId}/correction-confirmation-reference")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationCorrectionService.CorrectionReference>> correctionReference(
            @PathVariable(name = "id") long id, @PathVariable(name = "collaborationId") UUID collaborationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                correction.discoverConfirmation(id, collaborationId)));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.View>> invite(@PathVariable(name = "id") long id,
            @RequestBody ListingSigningCollaborationService.Invite input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.invite(id, input)));
    }

    @GetMapping("/{collaborationId}")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.View>> read(@PathVariable(name = "id") long id,
            @PathVariable(name = "collaborationId") UUID collaborationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.read(id, collaborationId)));
    }

    @PostMapping("/{collaborationId}/buyer-confirmation")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.BuyerConfirmation>> confirmBuyer(
            @PathVariable(name = "id") long id, @PathVariable(name = "collaborationId") UUID collaborationId,
            @RequestBody ListingSigningCollaborationService.BuyerInput input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                service.confirmBuyer(id, collaborationId, input)));
    }

    @GetMapping("/{collaborationId}/buyer-confirmation")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.BuyerConfirmation>> readBuyerConfirmation(
            @PathVariable(name = "id") long id, @PathVariable(name = "collaborationId") UUID collaborationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                service.readBuyerConfirmation(id, collaborationId)));
    }

    @PostMapping("/{collaborationId}/seller-confirmation")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.SellerConfirmation>> confirmSeller(
            @PathVariable(name = "id") long id, @PathVariable(name = "collaborationId") UUID collaborationId,
            @RequestBody ListingSigningCollaborationService.SellerInput input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                service.confirmSeller(id, collaborationId, input)));
    }

    @GetMapping("/{collaborationId}/seller-confirmation")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.SellerConfirmation>> readSellerConfirmation(
            @PathVariable(name = "id") long id, @PathVariable(name = "collaborationId") UUID collaborationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                service.readSellerConfirmation(id, collaborationId)));
    }

    @GetMapping("/{collaborationId}/registration-qualification")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.RegistrationQualification>> recheckRegistration(
            @PathVariable(name = "id") long id, @PathVariable(name = "collaborationId") UUID collaborationId,
            @RequestParam(name = "expectedCollaborationVersion") long expectedCollaborationVersion) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                service.recheckRegistration(id, collaborationId, expectedCollaborationVersion)));
    }

    @GetMapping("/{collaborationId}/registration")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.CurrentRegistration>> readRegistration(
            @PathVariable(name = "id") long id,
            @PathVariable(name = "collaborationId") UUID collaborationId) {
        return service.readRegistration(id, collaborationId)
                .map(view -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(view)))
                .orElseGet(() -> ResponseEntity.status(404).cacheControl(CacheControl.noStore()).build());
    }

    @PostMapping("/{collaborationId}/registration")
    public ResponseEntity<ApiResponse<ListingSigningCollaborationService.FormalReceipt>> register(
            @PathVariable(name = "id") long id, @PathVariable(name = "collaborationId") UUID collaborationId,
            @RequestBody ListingSigningCollaborationService.RegistrationInput input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(
                service.register(id, collaborationId, input)));
    }
}
