package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingViewingAppointmentService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/listings/{id}/viewing-appointments")
public class ListingViewingAppointmentController {
    private final ListingViewingAppointmentService service;

    public ListingViewingAppointmentController(ListingViewingAppointmentService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingViewingAppointmentService.Receipt>> schedule(
            @PathVariable(name = "id") long listing, @RequestBody ListingViewingAppointmentService.Input input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.schedule(listing, input)));
    }
}
