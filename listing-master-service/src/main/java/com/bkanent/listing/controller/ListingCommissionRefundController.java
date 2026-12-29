package com.bkanent.listing.controller;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.Mode;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingCommissionRefundService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.Set;

@RestController
@RequestMapping("/listings")
public final class ListingCommissionRefundController {
    private final ListingCommissionRefundService service;
    public ListingCommissionRefundController(ListingCommissionRefundService service){this.service=service;}
    @GetMapping("/commissions/{commissionId}/refunds/v1")
    public ResponseEntity<?> account(@PathVariable String commissionId,@RequestParam(defaultValue="10") int limit,@RequestParam(required=false) String before){return ok(service.account(commissionId,limit,before));}
    @PostMapping("/commissions/{commissionId}/refunds/requests/v1")
    public ResponseEntity<?> request(@PathVariable String commissionId,@RequestBody JsonNode body){
        exact(body,Set.of("requestId","expectedCommissionVersion","commissionDataHash","dealId","feeSide","requestedAmountYuan","reason"),Set.of());
        return ok(service.request(commissionId,new ListingCommissionRefundService.Request(text(body,"requestId"),version(body,"expectedCommissionVersion"),
            text(body,"commissionDataHash"),text(body,"dealId"),text(body,"feeSide"),text(body,"requestedAmountYuan"),text(body,"reason"))));
    }
    @GetMapping("/commission-refunds/mine/v1")
    public ResponseEntity<?> mine(@RequestParam(defaultValue="10") int limit,@RequestParam(required=false) String before){return ok(service.queue(Mode.READ_OWN,limit,before));}
    @GetMapping("/commission-refunds/store/v1")
    public ResponseEntity<?> store(@RequestParam(defaultValue="10") int limit,@RequestParam(required=false) String before){return ok(service.queue(Mode.READ_STORE,limit,before));}
    @GetMapping("/commission-refunds/{refundRequestId}/v1")
    public ResponseEntity<?> detail(@PathVariable String refundRequestId){return ok(service.detail(refundRequestId,Mode.READ_OWN));}
    @GetMapping("/commission-refunds/{refundRequestId}/store/v1")
    public ResponseEntity<?> storeDetail(@PathVariable String refundRequestId){return ok(service.detail(refundRequestId,Mode.READ_STORE));}
    @PostMapping("/commission-refunds/{refundRequestId}/decision/v1")
    public ResponseEntity<?> review(@PathVariable String refundRequestId,@RequestBody JsonNode body){return ok(service.decision(refundRequestId,decision(body)));}
    @PostMapping("/commission-refunds/{refundRequestId}/actual/v1")
    public ResponseEntity<?> actual(@PathVariable String refundRequestId,@RequestBody JsonNode body){
        exact(body,Set.of("requestId","expectedVersion","refundApprovalId","expectedCommissionVersion","amountYuan","refundedAt","evidenceRef"),Set.of());
        Instant at;try{at=Instant.parse(text(body,"refundedAt"));}catch(java.time.DateTimeException e){throw invalid();}
        return ok(service.register(refundRequestId,new ListingCommissionRefundService.Registration(text(body,"requestId"),version(body,"expectedVersion"),
            text(body,"refundApprovalId"),version(body,"expectedCommissionVersion"),text(body,"amountYuan"),at,text(body,"evidenceRef"))));
    }
    private static ListingCommissionRefundService.Decision decision(JsonNode body){
        exact(body,Set.of("requestId","expectedVersion","refundRequestHash","decision"),Set.of("reason"));
        return new ListingCommissionRefundService.Decision(text(body,"requestId"),version(body,"expectedVersion"),text(body,"refundRequestHash"),text(body,"decision"),
            body.hasNonNull("reason")?text(body,"reason"):null);
    }
    private static void exact(JsonNode b,Set<String> required,Set<String> optional){
        if(b==null||!b.isObject()||required.stream().anyMatch(k->!b.hasNonNull(k)))throw invalid();
        var names=b.fieldNames();while(names.hasNext()){String n=names.next();if(!required.contains(n)&&!optional.contains(n))throw invalid();}
    }
    private static String text(JsonNode b,String key){if(!b.get(key).isTextual())throw invalid();return b.get(key).textValue();}
    private static long version(JsonNode b,String key){var n=b.get(key);if(!n.isIntegralNumber()||!n.canConvertToLong())throw invalid();return n.longValue();}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T data){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(data));}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
