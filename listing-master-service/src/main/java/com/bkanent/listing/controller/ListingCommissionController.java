package com.bkanent.listing.controller;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingCommissionService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/listings/commissions")
public class ListingCommissionController {
    private final ListingCommissionService service;
    public ListingCommissionController(ListingCommissionService service){this.service=service;}
    @GetMapping("/mine/v1")
    public ResponseEntity<ApiResponse<ListingCommissionService.Page>> mine(@RequestParam(defaultValue="20") int limit,
            @RequestParam(required=false) String before,@RequestParam(required=false) String month){
        return ok(service.mine(limit,before,month));
    }
    @GetMapping("/issues/store/v1")
    public ResponseEntity<ApiResponse<ListingCommissionService.Page>> issues(@RequestParam(defaultValue="20") int limit,
            @RequestParam(required=false) String before,@RequestParam(required=false) String month){
        return ok(service.issues(limit,before,month));
    }
    @GetMapping("/mine/months/{month}/v1")
    public ResponseEntity<ApiResponse<ListingCommissionService.Month>> month(@PathVariable String month){return ok(service.month(month));}
    @GetMapping("/{commissionId}/v1")
    public ResponseEntity<ApiResponse<ListingCommissionService.Item>> detail(@PathVariable UUID commissionId){return ok(service.detail(commissionId));}
    @PostMapping("/{commissionId}/confirm/v1")
    public ResponseEntity<ApiResponse<ListingCommissionService.Receipt>> confirm(@PathVariable UUID commissionId,@RequestBody JsonNode body){
        exact(body,Set.of("requestId","expectedVersion","commissionDataHash","confirmDecision"));
        if(!body.get("confirmDecision").isBoolean())throw invalid();
        return ok(service.confirm(commissionId,new ListingCommissionService.Confirm(text(body,"requestId"),version(body),text(body,"commissionDataHash"),
                body.get("confirmDecision").booleanValue())));
    }
    @PostMapping("/{commissionId}/issue/v1")
    public ResponseEntity<ApiResponse<ListingCommissionService.Receipt>> issue(@PathVariable UUID commissionId,@RequestBody JsonNode body){
        return ok(service.issue(commissionId,issue(body)));
    }
    @PostMapping("/{commissionId}/review-issue/v1")
    public ResponseEntity<ApiResponse<ListingCommissionService.Receipt>> review(@PathVariable UUID commissionId,@RequestBody JsonNode body){
        return ok(service.reviewIssue(commissionId,issue(body)));
    }
    private static ListingCommissionService.Issue issue(JsonNode body){
        exact(body,Set.of("requestId","expectedVersion","commissionDataHash","reason"));
        return new ListingCommissionService.Issue(text(body,"requestId"),version(body),text(body,"commissionDataHash"),text(body,"reason"));
    }
    // 拒绝金额、归属、确认人等额外客户端字段，避免静默接收伪造事实。
    private static void exact(JsonNode body,Set<String> fields){
        if(body==null||!body.isObject()||body.size()!=fields.size())throw invalid();
        for(String field:fields)if(!body.hasNonNull(field))throw invalid();
    }
    private static String text(JsonNode body,String field){if(!body.get(field).isTextual())throw invalid();return body.get(field).textValue();}
    private static long version(JsonNode body){var v=body.get("expectedVersion");if(!v.isIntegralNumber()||!v.canConvertToLong())throw invalid();return v.longValue();}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T value){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
}
