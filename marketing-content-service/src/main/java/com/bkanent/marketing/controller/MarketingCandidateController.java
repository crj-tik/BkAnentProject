package com.bkanent.marketing.controller;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.listing.ListingMarketingCandidatePage;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.RagException;
import com.bkanent.marketing.service.MarketingCandidateReadClient;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/marketing/draft-listing-candidates")
public class MarketingCandidateController {
    private final MarketingCandidateReadClient candidates;

    public MarketingCandidateController(MarketingCandidateReadClient candidates) { this.candidates = candidates; }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingMarketingCandidatePage>> read(@RequestBody JsonNode request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(candidates.search(request)));
    }

    @PostMapping("/exact")
    public ResponseEntity<ApiResponse<ListingMarketingCandidatePage>> exact(@RequestBody JsonNode request) {
        if (request == null || !request.isObject() || request.size() != 2 || !request.has("listingRef")
                || !request.path("marketingUse").isTextual()) throw invalid();
        var ref = request.path("listingRef");
        if (!ref.isObject() || ref.size() != 2 || !ref.path("sourceSystem").isTextual()
                || !ref.path("sourceId").isTextual()) throw invalid();
        var use = request.path("marketingUse").textValue();
        if (!java.util.Set.of("FOR_SALE", "SHOWCASE", "COMPLETED_CASE").contains(use)) throw invalid();
        com.bkanent.common.listing.ListingRef listingRef;
        try {
            listingRef = new com.bkanent.common.listing.ListingRef(ref.path("sourceSystem").textValue(),
                    ref.path("sourceId").textValue());
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(candidates.exact(listingRef, use)));
    }

    @PostMapping("/case-alternatives")
    public ResponseEntity<ApiResponse<com.bkanent.common.listing.ListingMarketingCaseAlternatives>> alternatives(
            @RequestBody ListingMarketingCandidateCheckInput request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(candidates.caseAlternatives(request)));
    }

    private static RagException invalid() {
        return new RagException(com.bkanent.common.rag.RagErrorCode.INVALID_ARGUMENT);
    }

    @PostMapping("/check")
    public ResponseEntity<ApiResponse<ListingMarketingCandidatePage.Item>> check(@RequestBody ListingMarketingCandidateCheckInput request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(candidates.check(request)));
    }

    @ExceptionHandler(RagException.class)
    public ResponseEntity<ApiResponse<Void>> sourceError(RagException error) {
        int status = switch (error.code()) {
            case INVALID_ARGUMENT -> 400;
            case AUTHENTICATION_FAILED, AUTHENTICATION_EXPIRED -> 401;
            case FORBIDDEN -> 403;
            case SOURCE_VERSION_CONFLICT -> 409;
            default -> 503;
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail(error.code().name(), "当前用途无法查询营销房源候选"));
    }

    @ExceptionHandler(AuthzException.class)
    public ResponseEntity<ApiResponse<Void>> authorization(AuthzException error) {
        return ResponseEntity.status(error.code().httpStatus()).cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail(error.code().name(), "当前身份无权查询营销房源候选"));
    }
}
