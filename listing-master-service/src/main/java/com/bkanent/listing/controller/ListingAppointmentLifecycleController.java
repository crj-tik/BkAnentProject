package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.CancelInput;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.Cancellation;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.CancellationNoticePage;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.Current;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.HistoryPage;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.Source;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/listings")
public class ListingAppointmentLifecycleController {
    private final ListingAppointmentLifecycleService service;

    public ListingAppointmentLifecycleController(ListingAppointmentLifecycleService service) {
        this.service = service;
    }

    @GetMapping("/{id}/{kind:viewing-appointments|temporary-viewing-appointments}/{appointmentId}")
    public ResponseEntity<ApiResponse<Current>> current(@PathVariable(name = "id") long listing,
            @PathVariable(name = "kind") String kind, @PathVariable(name = "appointmentId") UUID appointment) {
        return privateResponse(service.current(source(kind), listing, appointment));
    }

    @PostMapping("/{id}/{kind:viewing-appointments|temporary-viewing-appointments}/{appointmentId}/cancel")
    public ResponseEntity<ApiResponse<Cancellation>> cancel(@PathVariable(name = "id") long listing,
            @PathVariable(name = "kind") String kind, @PathVariable(name = "appointmentId") UUID appointment,
            @RequestBody CancelInput input) {
        return privateResponse(service.cancel(source(kind), listing, appointment, input));
    }

    @GetMapping("/temporary-buyers/{buyerRef}/viewing-appointment-history/v1")
    public ResponseEntity<ApiResponse<HistoryPage>> temporaryHistory(@PathVariable(name = "buyerRef") UUID buyerRef,
            @RequestParam(name = "limit", defaultValue = "10") int limit,
            @RequestParam(name = "after", defaultValue = "") String after) {
        return privateResponse(service.temporaryHistory(buyerRef, limit, after));
    }

    @GetMapping("/viewing-appointment-cancellation-notices/v1")
    public ResponseEntity<ApiResponse<CancellationNoticePage>> cancellationNotices(
            @RequestParam(name = "limit", defaultValue = "10") int limit,
            @RequestParam(name = "after", defaultValue = "") String after) {
        return privateResponse(service.cancellationNotices(limit, after));
    }

    private static Source source(String kind) {
        return "viewing-appointments".equals(kind) ? Source.FORMAL : Source.TEMPORARY;
    }

    private static <T> ResponseEntity<ApiResponse<T>> privateResponse(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }
}
