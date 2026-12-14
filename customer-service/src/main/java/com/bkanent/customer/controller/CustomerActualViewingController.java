package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerActualViewingService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/customers/{buyerId}/actual-viewings")
public class CustomerActualViewingController {
    private final CustomerActualViewingService viewings;

    public CustomerActualViewingController(CustomerActualViewingService viewings) { this.viewings = viewings; }

    @PostMapping
    public ResponseEntity<ApiResponse<CustomerActualViewingService.Trip>> record(
            @PathVariable(name = "buyerId") long buyerId, @RequestBody CustomerActualViewingService.Registration request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(viewings.record(buyerId, request)));
    }

    // POST 承载精确发生时间，不写记录，也不在 URL 里传业务时间。
    @PostMapping("/anomaly-precheck")
    public ResponseEntity<ApiResponse<CustomerActualViewingService.AnomalyPrecheck>> precheck(
            @PathVariable(name = "buyerId") long buyerId, @RequestBody CustomerActualViewingService.PrecheckRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(viewings.precheck(buyerId, request)));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<CustomerActualViewingService.History>> history(
            @PathVariable(name = "buyerId") long buyerId,
            @RequestParam(name = "after", defaultValue = "") String after,
            @RequestParam(name = "limit", defaultValue = "10") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(viewings.history(buyerId, after, limit)));
    }

    @GetMapping("/{tripId}")
    public ResponseEntity<ApiResponse<CustomerActualViewingService.Trip>> read(
            @PathVariable(name = "buyerId") long buyerId, @PathVariable(name = "tripId") UUID tripId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(viewings.read(buyerId, tripId)));
    }
}
