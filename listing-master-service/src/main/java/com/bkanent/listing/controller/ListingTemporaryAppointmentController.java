package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingTemporaryAppointmentService;
import com.bkanent.listing.service.ListingTemporaryAppointmentService.Input;
import com.bkanent.listing.service.ListingTemporaryAppointmentService.Receipt;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/listings/{id}/temporary-viewing-appointments")
public class ListingTemporaryAppointmentController {
    private final ListingTemporaryAppointmentService appointments;

    public ListingTemporaryAppointmentController(ListingTemporaryAppointmentService appointments) {
        this.appointments = appointments;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<Receipt>> schedule(@PathVariable(name = "id") long listing, @RequestBody Input input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(appointments.schedule(listing, input)));
    }
}
