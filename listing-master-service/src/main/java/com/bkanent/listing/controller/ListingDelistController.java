package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.model.ListingDelistRequest;
import com.bkanent.listing.service.ListingDelistService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/listings/{id}/delist")
public class ListingDelistController {
    private final ListingDelistService service;

    public ListingDelistController(ListingDelistService service) { this.service = service; }

    @PostMapping
    public ApiResponse<ListingDelistService.Receipt> delist(@PathVariable(name = "id") long id,
                                                           @RequestBody ListingDelistRequest request) {
        return ApiResponse.ok(service.delist(id, request));
    }

    @GetMapping("/latest-snapshot")
    public ApiResponse<ListingDelistService.SnapshotResult> latestSnapshot(@PathVariable(name = "id") long id) {
        return ApiResponse.ok(service.latestSnapshot(id));
    }
}
