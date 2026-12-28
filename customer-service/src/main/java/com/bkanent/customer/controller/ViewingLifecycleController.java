package com.bkanent.customer.controller;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.ViewingLifecycleService;
import com.bkanent.customer.service.ViewingLifecycleService.Target;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/** 本人逐套实看的有效时间、审计记录和封存后说明；不提供删除、跨月或审核入口。 */
@RestController
@RequestMapping({"/customers/{buyerId}/actual-viewings/{tripId}/items/{listingId}/lifecycle/v1",
        "/customers/temporary-buyers/{buyerRef}/actual-viewings/{tripId}/items/{listingId}/lifecycle/v1"})
public class ViewingLifecycleController {
    private final ViewingLifecycleService service;
    public ViewingLifecycleController(ViewingLifecycleService service){this.service=service;}

    @GetMapping
    public ResponseEntity<ApiResponse<ViewingLifecycleService.Current>> current(
        @PathVariable(name="buyerId",required=false) Long buyer,@PathVariable(name="buyerRef",required=false) UUID temporary,
        @PathVariable(name="tripId") UUID trip,@PathVariable(name="listingId") long listing) {
        return response(service.current(target(buyer,temporary,trip,listing)));
    }

    @GetMapping("/history")
    public ResponseEntity<ApiResponse<ViewingLifecycleService.Page>> history(
        @PathVariable(name="buyerId",required=false) Long buyer,@PathVariable(name="buyerRef",required=false) UUID temporary,
        @PathVariable(name="tripId") UUID trip,@PathVariable(name="listingId") long listing,
        @RequestParam(name="limit",defaultValue="10") int limit,@RequestParam(name="before",defaultValue="") String before) {
        return response(service.history(target(buyer,temporary,trip,listing),before,limit));
    }

    @PostMapping("/time-correction")
    public ResponseEntity<ApiResponse<ViewingLifecycleService.Event>> correct(
        @PathVariable(name="buyerId",required=false) Long buyer,@PathVariable(name="buyerRef",required=false) UUID temporary,
        @PathVariable(name="tripId") UUID trip,@PathVariable(name="listingId") long listing,
        @RequestBody ViewingLifecycleService.Correction command) {
        return response(service.correct(target(buyer,temporary,trip,listing),command));
    }

    @PostMapping("/problem-notes")
    public ResponseEntity<ApiResponse<ViewingLifecycleService.Event>> annotate(
        @PathVariable(name="buyerId",required=false) Long buyer,@PathVariable(name="buyerRef",required=false) UUID temporary,
        @PathVariable(name="tripId") UUID trip,@PathVariable(name="listingId") long listing,
        @RequestBody ViewingLifecycleService.ProblemNote command) {
        return response(service.annotate(target(buyer,temporary,trip,listing),command));
    }

    private static Target target(Long buyer,UUID temporary,UUID trip,long listing) {
        if((buyer==null)==(temporary==null))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return buyer==null?Target.temporary(temporary,trip,listing):Target.formal(buyer,trip,listing);
    }
    private static <T> ResponseEntity<ApiResponse<T>> response(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(result));
    }
}
