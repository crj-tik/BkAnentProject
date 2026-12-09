package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.CancelInput;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.Cancellation;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.Current;
import com.bkanent.listing.service.ListingAppointmentLifecycleService.Source;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/{kind:viewing-appointments|temporary-viewing-appointments}/{appointmentId}")
public class ListingAppointmentLifecycleController {
    private final ListingAppointmentLifecycleService service;

    public ListingAppointmentLifecycleController(ListingAppointmentLifecycleService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<Current>> current(@PathVariable(name = "id") long listing,
            @PathVariable(name = "kind") String kind, @PathVariable(name = "appointmentId") UUID appointment) {
        return privateResponse(service.current(source(kind), listing, appointment));
    }

    @PostMapping("/cancel")
    public ResponseEntity<ApiResponse<Cancellation>> cancel(@PathVariable(name = "id") long listing,
            @PathVariable(name = "kind") String kind, @PathVariable(name = "appointmentId") UUID appointment,
            @RequestBody CancelInput input) {
        return privateResponse(service.cancel(source(kind), listing, appointment, input));
    }

    private static Source source(String kind) {
        return "viewing-appointments".equals(kind) ? Source.FORMAL : Source.TEMPORARY;
    }

    private static <T> ResponseEntity<ApiResponse<T>> privateResponse(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));
    }
}
