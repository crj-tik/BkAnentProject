package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningPrecheckService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/listings/{id}/signing/precheck")
public class ListingSigningPrecheckController {
    private final ListingSigningPrecheckService signing;

    public ListingSigningPrecheckController(ListingSigningPrecheckService signing) { this.signing = signing; }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingSigningPrecheckService.Result>> precheck(@PathVariable(name = "id") long id,
            @RequestBody ListingSigningPrecheckService.Input input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(signing.preview(id, input)));
    }
}
