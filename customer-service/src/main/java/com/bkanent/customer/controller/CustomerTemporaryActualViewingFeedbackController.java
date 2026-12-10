package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerActualViewingFeedbackService;
import com.bkanent.customer.service.CustomerActualViewingFeedbackService.Confirmation;
import com.bkanent.customer.service.CustomerActualViewingFeedbackService.History;
import com.bkanent.customer.service.CustomerActualViewingFeedbackService.TemporaryFeedback;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/customers/temporary-buyers/{buyerRef}/actual-viewings/{tripId}/items/{listingId}/feedback/v1")
public class CustomerTemporaryActualViewingFeedbackController {
    private final CustomerActualViewingFeedbackService service;

    public CustomerTemporaryActualViewingFeedbackController(CustomerActualViewingFeedbackService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<TemporaryFeedback>> current(@PathVariable(name = "buyerRef") UUID buyer,
            @PathVariable(name = "tripId") UUID trip, @PathVariable(name = "listingId") long listing) {
        return response(service.currentTemporary(buyer, trip, listing));
    }

    @GetMapping("/history")
    public ResponseEntity<ApiResponse<History<TemporaryFeedback>>> history(@PathVariable(name = "buyerRef") UUID buyer,
            @PathVariable(name = "tripId") UUID trip, @PathVariable(name = "listingId") long listing,
            @RequestParam(name = "before", defaultValue = "") String before,
            @RequestParam(name = "limit", defaultValue = "10") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(service.temporaryHistory(buyer, trip, listing, before, limit)));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<TemporaryFeedback>> confirm(@PathVariable(name = "buyerRef") UUID buyer,
            @PathVariable(name = "tripId") UUID trip, @PathVariable(name = "listingId") long listing,
            @RequestBody Confirmation confirmation) {
        return response(service.confirmTemporary(buyer, trip, listing, confirmation));
    }

    private static ResponseEntity<ApiResponse<TemporaryFeedback>> response(TemporaryFeedback feedback) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(feedback));
    }
}
