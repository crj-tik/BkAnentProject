package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingTemporaryAppointmentService;
import com.bkanent.listing.service.ListingTemporaryAppointmentService.Input;
import com.bkanent.listing.service.ListingTemporaryAppointmentService.Receipt;
import com.bkanent.listing.service.ListingTemporaryAppointmentService.SourceVersion;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/listings/{id}")
public class ListingTemporaryAppointmentController {
    private final ListingTemporaryAppointmentService appointments;

    public ListingTemporaryAppointmentController(ListingTemporaryAppointmentService appointments) {
        this.appointments = appointments;
    }

    @GetMapping("/temporary-viewing-appointment-source/v1")
    public ResponseEntity<ApiResponse<SourceVersion>> sourceVersion(@PathVariable(name = "id") long listing) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(appointments.sourceVersion(listing)));
    }

    @PostMapping("/temporary-viewing-appointments")
    public ResponseEntity<ApiResponse<Receipt>> schedule(@PathVariable(name = "id") long listing, @RequestBody Input input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(appointments.schedule(listing, input)));
    }
}
