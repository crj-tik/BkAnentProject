package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.model.ListingRelistPrecheckResponse;
import com.bkanent.listing.service.ListingDelistService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/listings/{id}/relist")
public class ListingRelistController {
    private final ListingDelistService service;

    public ListingRelistController(ListingDelistService service) { this.service = service; }

    @GetMapping("/precheck")
    public ApiResponse<ListingRelistPrecheckResponse> precheck(@PathVariable(name = "id") long id) {
        return ApiResponse.ok(service.relistPrecheck(id));
    }
}
