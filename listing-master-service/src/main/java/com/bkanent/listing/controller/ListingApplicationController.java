package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.model.ListingApplicationRequest;
import com.bkanent.listing.model.ListingApplicationResponse;
import com.bkanent.listing.model.ListingApplicationReviewRequest;
import com.bkanent.listing.model.ListingApplicationReviewResponse;
import com.bkanent.listing.service.ListingApplicationService;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/listings/{id}/listing-applications")
public class ListingApplicationController {
    private final ListingApplicationService service;

    public ListingApplicationController(ListingApplicationService service) { this.service = service; }

    @PostMapping
    public ApiResponse<ListingApplicationResponse> submit(@PathVariable(name = "id") long id,
                                                         @RequestBody ListingApplicationRequest request) {
        return ApiResponse.ok(service.submit(id, request));
    }

    @GetMapping("/{applicationId}")
    public ApiResponse<ListingApplicationResponse> get(@PathVariable(name = "id") long id,
                                                      @PathVariable(name = "applicationId") String applicationId) {
        return ApiResponse.ok(service.get(id, applicationId));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> invalidBody() {
        return ResponseEntity.badRequest().body(ApiResponse.fail("INVALID_ARGUMENT", "INVALID_ARGUMENT"));
    }

    @PostMapping("/{applicationId}/review")
    public ApiResponse<ListingApplicationReviewResponse> review(@PathVariable(name = "id") long id,
            @PathVariable(name = "applicationId") String applicationId,
            @RequestBody ListingApplicationReviewRequest request) {
        return ApiResponse.ok(service.review(id, applicationId, request));
    }

    @GetMapping("/{applicationId}/review")
    public ApiResponse<ListingApplicationReviewResponse> getReview(@PathVariable(name = "id") long id,
            @PathVariable(name = "applicationId") String applicationId) {
        return ApiResponse.ok(service.getReview(id, applicationId));
    }
}
