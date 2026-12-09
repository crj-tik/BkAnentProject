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
