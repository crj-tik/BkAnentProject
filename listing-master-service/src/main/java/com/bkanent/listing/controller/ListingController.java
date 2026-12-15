package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.model.HealthStatusDTO;
import com.bkanent.common.model.ListingDTO;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.listing.model.ListingCorrectionRequest;
import com.bkanent.listing.model.ListingBuyerSearchQuery;
import com.bkanent.listing.model.ListingBuyerSearchResponse;
import com.bkanent.listing.model.ListingBuyerViewResponse;
import com.bkanent.listing.model.ListingDetailResponse;
import com.bkanent.listing.model.ListingOcrRecognizeRequest;
import com.bkanent.listing.model.ListingQueryRequest;
import com.bkanent.listing.model.ListingStatusUpdateRequest;
import com.bkanent.listing.model.ListingUpsertRequest;
import com.bkanent.listing.model.ListingVerifyRequest;
import com.bkanent.listing.service.ListingManagementService;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/**
 * Listing management controller.
 */
@RestController
@RequestMapping("/listings")
public class ListingController {

    private final ListingManagementService listingManagementService;

    public ListingController(ListingManagementService listingManagementService) {
        this.listingManagementService = listingManagementService;
    }

    @PostMapping
    public ApiResponse<ListingDetailResponse> create(@RequestBody ListingUpsertRequest request) {
        return ApiResponse.ok(listingManagementService.createListing(request));
    }

    @PutMapping("/{id}")
    public ApiResponse<ListingDetailResponse> update(@PathVariable(name = "id") Long id,
                                                       @RequestBody ListingCorrectionRequest request) {
        return ApiResponse.ok(listingManagementService.updateListing(id, request));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable(name = "id") Long id) {
        listingManagementService.deleteListing(id);
        return ApiResponse.ok(null);
    }

    @GetMapping("/{id}")
    public ApiResponse<ListingDetailResponse> detail(@PathVariable(name = "id") Long id) {
        return ApiResponse.ok(listingManagementService.getManagedListingDetail(id));
    }

    @GetMapping("/search")
    public ApiResponse<List<ListingDetailResponse>> search(@RequestParam(name = "keyword", required = false) String keyword,
                                                           @RequestParam(name = "status", required = false) String status,
                                                           @RequestParam(name = "brokerId", required = false) Long brokerId,
                                                           @RequestParam(name = "minArea", required = false) BigDecimal minArea,
                                                           @RequestParam(name = "maxArea", required = false) BigDecimal maxArea,
                                                           @RequestParam(name = "minTotalPrice", required = false) BigDecimal minTotalPrice,
                                                           @RequestParam(name = "maxTotalPrice", required = false) BigDecimal maxTotalPrice,
                                                           @RequestParam(name = "verifiedOnly", required = false) Boolean verifiedOnly) {
        return ApiResponse.ok(listingManagementService.searchListings(new ListingQueryRequest(
                keyword,
                status,
                brokerId,
                minArea,
                maxArea,
                minTotalPrice,
                maxTotalPrice,
                verifiedOnly
        )));
    }

    @GetMapping
    public ApiResponse<List<ListingDTO>> searchSummary(@RequestParam(name = "keyword", required = false, defaultValue = "") String keyword) {
        return ApiResponse.ok(listingManagementService.searchListingSummaries(keyword));
    }

    @PutMapping("/{id}/status")
    public ApiResponse<ListingDetailResponse> updateStatus(@PathVariable(name = "id") Long id,
                                                           @RequestBody ListingStatusUpdateRequest request) {
        return ApiResponse.ok(listingManagementService.updateStatus(id, request));
    }

    @PutMapping("/{id}/assets")
    public ApiResponse<ListingDetailResponse> bindAssets(@PathVariable(name = "id") Long id,
                                                         @RequestBody ListingCorrectionRequest request) {
        return ApiResponse.ok(listingManagementService.bindAssets(id, request));
    }

    @PostMapping("/{id}/assets/legacy-register")
    public ApiResponse<Integer> registerLegacyAssets(@PathVariable(name = "id") Long id) {
        return ApiResponse.ok(listingManagementService.registerLegacyAssets(id));
    }

    @DeleteMapping("/assets/{assetId}")
    public ApiResponse<Void> retireAsset(@PathVariable(name = "assetId") Long assetId,
                                         @RequestParam(name = "expectedVersion") long expectedVersion) {
        listingManagementService.retireAsset(assetId, expectedVersion);
        return ApiResponse.ok(null);
    }

    @GetMapping("/buyer/search")
    public ResponseEntity<ApiResponse<ListingBuyerSearchResponse>> searchBuyerListings(
            @RequestParam(name = "districtCode", required = false) String districtCode,
            @RequestParam(name = "communityName", required = false) String communityName,
            @RequestParam(name = "layout", required = false) String layout,
            @RequestParam(name = "minArea", required = false) BigDecimal minArea,
            @RequestParam(name = "maxArea", required = false) BigDecimal maxArea,
            @RequestParam(name = "minAskingPriceYuan", required = false) BigDecimal minAskingPriceYuan,
            @RequestParam(name = "maxAskingPriceYuan", required = false) BigDecimal maxAskingPriceYuan,
            @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                ApiResponse.ok(listingManagementService.searchBuyerListings(new ListingBuyerSearchQuery(
                        districtCode, communityName, layout, minArea, maxArea,
                        minAskingPriceYuan, maxAskingPriceYuan, cursor, limit))));
    }

    @GetMapping("/{listingId}/temporary-actual-viewing-source/v1")
    public ResponseEntity<ApiResponse<ListingManagementService.TemporaryActualViewingSource>> temporaryActualViewingSource(
            @PathVariable(name = "listingId") long listingId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(listingManagementService.temporaryActualViewingSource(listingId)));
    }

    @GetMapping("/buyer/{id}")
    public ResponseEntity<ApiResponse<ListingBuyerViewResponse>> getBuyerDetail(@PathVariable(name = "id") Long id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(listingManagementService.getBuyerDetail(id)));
    }

    @PostMapping("/{id}/ocr")
    public ApiResponse<ListingDetailResponse> recognizeOcr(@PathVariable(name = "id") Long id,
                                                           @RequestBody ListingOcrRecognizeRequest request) {
        return ApiResponse.ok(listingManagementService.recognizeOcr(id, request));
    }

    @PostMapping("/{id}/verify")
    public ApiResponse<ListingDetailResponse> verify(@PathVariable(name = "id") Long id,
                                                     @RequestBody ListingVerifyRequest request) {
        return ApiResponse.ok(listingManagementService.verifyAuthenticity(id, request));
    }

    @GetMapping("/health")
    public ApiResponse<HealthStatusDTO> health() {
        return ApiResponse.ok(new HealthStatusDTO("listing-master-service", "UP", "1.0.0-SNAPSHOT"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> malformedBody() {
        return ApiResponse.fail(RagErrorCode.INVALID_ARGUMENT.name(), RagErrorCode.INVALID_ARGUMENT.name());
    }
}
