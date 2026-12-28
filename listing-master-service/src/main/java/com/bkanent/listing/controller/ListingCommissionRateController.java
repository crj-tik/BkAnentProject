package com.bkanent.listing.controller;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingCommissionRateService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Set;

@RestController
@RequestMapping("/listings")
public final class ListingCommissionRateController {
    private final ListingCommissionRateService service;
    public ListingCommissionRateController(ListingCommissionRateService service){this.service=service;}
    @GetMapping("/{listingId}/signing/fee-rates/{sourceKind}/{sourceId}/v1")
    public ResponseEntity<?> read(@PathVariable long listingId,@PathVariable String sourceKind,@PathVariable String sourceId){
        return ok(service.read(listingId,sourceKind,sourceId));
    }
    @PostMapping("/{listingId}/signing/fee-rates/{sourceKind}/{sourceId}/{side}/request/v1")
    public ResponseEntity<?> request(@PathVariable long listingId,@PathVariable String sourceKind,@PathVariable String sourceId,@PathVariable String side,@RequestBody JsonNode body){
        exact(body,Set.of("requestId","expectedVersion","rateBps","reason"));
        if(!body.get("rateBps").isIntegralNumber()||!body.get("rateBps").canConvertToInt())throw invalid();
        return ok(service.request(listingId,sourceKind,sourceId,side,new ListingCommissionRateService.Request(text(body,"requestId"),version(body),
                body.get("rateBps").intValue(),text(body,"reason"))));
    }
    @GetMapping("/commission-rate-reviews/store/v1")
    public ResponseEntity<?> queue(@RequestParam(defaultValue="10") int limit,@RequestParam(required=false) String before){return ok(service.queue(limit,before));}
    @GetMapping("/commission-rate-reviews/{proposalId}/v1")
    public ResponseEntity<?> detail(@PathVariable String proposalId){return ok(service.detail(proposalId));}
    @PostMapping("/commission-rate-reviews/{proposalId}/review/v1")
    public ResponseEntity<?> review(@PathVariable String proposalId,@RequestBody JsonNode body){
        exact(body,Set.of("requestId","expectedVersion","proposalHash","approved","reason"));
        if(!body.get("approved").isBoolean())throw invalid();
        return ok(service.review(proposalId,new ListingCommissionRateService.Review(text(body,"requestId"),version(body),
                text(body,"proposalHash"),body.get("approved").booleanValue(),text(body,"reason"))));
    }
    @GetMapping("/commission-rate-reviews/supervisor/v1")
    public ResponseEntity<?> supervisorQueue(@RequestParam(defaultValue="10") int limit,@RequestParam(required=false) String before){return ok(service.queue(limit,before,true));}
    @GetMapping("/commission-rate-reviews/{proposalId}/supervisor/v1")
    public ResponseEntity<?> supervisorDetail(@PathVariable String proposalId){return ok(service.detail(proposalId,true));}
    @PostMapping("/commission-rate-reviews/{proposalId}/supervisor-review/v1")
    public ResponseEntity<?> supervisorReview(@PathVariable String proposalId,@RequestBody JsonNode body){
        exact(body,Set.of("requestId","expectedVersion","proposalHash","approved","reason"));
        if(!body.get("approved").isBoolean())throw invalid();
        return ok(service.review(proposalId,new ListingCommissionRateService.Review(text(body,"requestId"),version(body),
            text(body,"proposalHash"),body.get("approved").booleanValue(),text(body,"reason")),true));
    }
    private static void exact(JsonNode b,Set<String> keys){if(b==null||!b.isObject()||b.size()!=keys.size()||keys.stream().anyMatch(k->!b.hasNonNull(k)))throw invalid();}
    private static String text(JsonNode b,String key){if(!b.get(key).isTextual())throw invalid();return b.get(key).textValue();}
    private static long version(JsonNode b){var n=b.get("expectedVersion");if(!n.isIntegralNumber()||!n.canConvertToLong())throw invalid();return n.longValue();}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T data){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(data));}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
