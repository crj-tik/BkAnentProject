package com.bkanent.listing.controller;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.listing.source.ListingBusinessApiException;
import com.bkanent.listing.source.ListingMarketingCandidateService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/listings/business/v1/marketing-candidates")
public class ListingMarketingCandidateController {
    private final ListingMarketingCandidateService service;

    public ListingMarketingCandidateController(ListingMarketingCandidateService service) { this.service = service; }

    @PostMapping
    ResponseEntity<ApiResponse<ListingMarketingCandidatePage>> search(@RequestBody JsonNode request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.search(request)));
    }

    @PostMapping("/check")
    ResponseEntity<ApiResponse<ListingMarketingCandidatePage.Item>> check(@RequestBody ListingMarketingCandidateCheckInput request) {
        VerifiedDomainAuthorization.requireOperation("marketing.draft.write.own");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.check(request)));
    }

    @ExceptionHandler(ListingBusinessApiException.class)
    ResponseEntity<ApiResponse<Void>> sourceError(ListingBusinessApiException error) {
        return ResponseEntity.status(error.status()).cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail(error.code(), "当前用途无法查询房源候选"));
    }

    @ExceptionHandler(AuthzException.class)
    ResponseEntity<ApiResponse<Void>> authorization(AuthzException error) {
        return ResponseEntity.status(error.code().httpStatus()).cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail(error.code().name(), "当前身份无权查询房源候选"));
    }
}
